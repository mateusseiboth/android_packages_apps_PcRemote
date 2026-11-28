package org.lineageos.pcremote.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge

/** Remote desktop settings, opened from Settings > System > Remote desktop. */
class RemoteSettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { RemoteTheme { RemoteScreen(onBack = ::finish) } }
    }
}
