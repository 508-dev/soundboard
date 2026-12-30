package dev.co508.soundboard

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import dev.co508.soundboard.audio.PlaybackService
import dev.co508.soundboard.ui.components.AppScaffold
import dev.co508.soundboard.ui.theme.SoundboardTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            SoundboardTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    RequestNotificationPermission()
                    AppScaffold()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Safety net: if the engine is playing or waiting to resume while the
        // service is down, bring the service back now, while the app is in the
        // foreground and Android allows starting it. The engine cannot do this
        // itself, because focus regain happens in the background.
        if ((application as SoundboardApp).engine.currentActivity.keepsServiceAlive) {
            PlaybackService.start(this)
        }
    }
}

/**
 * Asks for POST_NOTIFICATIONS once on first launch (API 33+).
 *
 * Playback still works if the user declines — the foreground service starts
 * either way — but the notification, and with it the "Stop all" control, is
 * silently withheld by the system.
 */
@Composable
private fun RequestNotificationPermission() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return

    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    LaunchedEffect(Unit) {
        val granted =
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        if (!granted) launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}
