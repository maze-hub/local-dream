package io.github.xororz.localdream

import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import io.github.xororz.localdream.service.WebAccessService
import io.github.xororz.localdream.ui.components.NetworkAccessDialog
import io.github.xororz.localdream.ui.components.WebClientAccessDialog
import io.github.xororz.localdream.ui.theme.LocalDreamTheme
import io.github.xororz.localdream.ui.theme.LocalThemeController
import io.github.xororz.localdream.ui.theme.rememberThemeController
import kotlinx.coroutines.delay

/**
 * The screen while authorized web access is on: every pixel off on an OLED
 * panel, while the device stays awake so the control server and the backend
 * keep running at full speed.
 *
 * Touch does nothing, so a tap that only keeps the screen awake cannot leave
 * it; Android Back returns to the app. Access itself keeps running either way.
 * Authorization dialogs still appear above the black layer.
 */
class WebBlackScreenActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // The window's own brightness, restored when this window goes away. It
        // dims the backlight of an LCD; an OLED is dark either way.
        window.attributes = window.attributes.apply { screenBrightness = 0f }
        // Black before Compose draws its first frame as well.
        window.setBackgroundDrawable(ColorDrawable(android.graphics.Color.BLACK))
        enableEdgeToEdge()
        hideSystemBars()
        setContent {
            val themeController = rememberThemeController()
            CompositionLocalProvider(LocalThemeController provides themeController) {
                LocalDreamTheme(themeController.state) {
                    val running by WebAccessService.isRunning.collectAsState()
                    LaunchedEffect(running) {
                        if (!running) finish()
                    }
                    BlackScreenContent()
                }
            }
        }
    }

    // A dialog shown above the black layer brings the bars back for its own
    // window; hide them again once this window has focus.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun hideSystemBars() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }
}

@Composable
private fun BlackScreenContent() {
    var hintVisible by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        delay(HINT_HIDE_DELAY_MS)
        hintVisible = false
    }
    // Intentionally literal black, in every theme.
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.BottomCenter,
    ) {
        AnimatedVisibility(visible = hintVisible, enter = fadeIn(), exit = fadeOut()) {
            Text(
                text = stringResource(R.string.web_black_hint),
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = HINT_ALPHA),
                modifier = Modifier.padding(bottom = 48.dp),
            )
        }
        NetworkAccessDialog()
        WebClientAccessDialog()
    }
}

// How long "press Back to return" stays readable before the screen is fully black.
private const val HINT_HIDE_DELAY_MS = 5_000L
private const val HINT_ALPHA = 0.3f
