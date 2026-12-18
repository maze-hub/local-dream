package io.github.xororz.localdream.ui.components

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import io.github.xororz.localdream.R

/** Whether this app may talk to the local network. */
object LocalNetworkPermission {
    // Android 17 (API 37) introduced the permission. Earlier systems let
    // every app use the LAN, and do not know the permission at all.
    private const val ANDROID_17 = 37
    const val NAME: String = Manifest.permission.ACCESS_LOCAL_NETWORK

    fun granted(context: Context): Boolean = Build.VERSION.SDK_INT < ANDROID_17 ||
        ContextCompat.checkSelfPermission(context, NAME) == PackageManager.PERMISSION_GRANTED
}

/** Runs an action that needs the LAN; see [rememberLocalNetworkGate]. */
class LocalNetworkGate internal constructor(internal val run: (() -> Unit) -> Unit)

/**
 * Gate for everything that talks to other devices on the LAN: host mode, web
 * access, connecting to a host, and exposing the generation port. On Android
 * 17 and newer the first use asks for the local network permission and the
 * action runs once it is granted; elsewhere the action runs at once.
 *
 * When the request is refused the user gets a short explanation and a way to
 * the app settings, because a second request would fail silently.
 */
@Composable
fun rememberLocalNetworkGate(): LocalNetworkGate {
    val context = LocalContext.current
    var waiting by remember { mutableStateOf<(() -> Unit)?>(null) }
    var showDenied by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = waiting
        waiting = null
        if (granted) action?.invoke() else showDenied = true
    }
    if (showDenied) {
        AlertDialog(
            onDismissRequest = { showDenied = false },
            title = { Text(stringResource(R.string.lan_permission_title)) },
            text = { Text(stringResource(R.string.lan_permission_text)) },
            confirmButton = {
                TextButton(onClick = {
                    showDenied = false
                    runCatching {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null),
                            ),
                        )
                    }
                }) {
                    Text(stringResource(R.string.lan_permission_open_settings))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDenied = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
    return remember(launcher) {
        LocalNetworkGate { action ->
            if (LocalNetworkPermission.granted(context)) {
                action()
            } else {
                waiting = action
                launcher.launch(LocalNetworkPermission.NAME)
            }
        }
    }
}
