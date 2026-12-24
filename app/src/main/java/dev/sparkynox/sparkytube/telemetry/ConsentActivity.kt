package dev.sparkynox.sparkytube.telemetry

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.sparkynox.sparkytube.ui.SparkyTheme

class ConsentActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SparkyTheme {
                BackHandler { moveTaskToBack(true) }
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp)) {
                        Text("Help improve SparkyTube?", style = MaterialTheme.typography.headlineMedium)
                        Spacer(Modifier.height(16.dp))
                        Text(
                            "If you accept, the app sends our server: a random install ID, app and Android version, " +
                                "phone model, your phone's region setting, time spent, features used, how many videos " +
                                "you watch (short and long), and crash reports.\n\n" +
                                "No video titles, account details or GPS location are sent, and IP addresses are not saved.\n\n" +
                                "The app works the same if you decline. You can change this later from Feedback / Report."
                        )
                        Spacer(Modifier.height(24.dp))
                        Button(onClick = { done(true) }, Modifier.fillMaxWidth()) { Text("Accept") }
                        OutlinedButton(onClick = { done(false) }, Modifier.fillMaxWidth()) { Text("Decline") }
                    }
                }
            }
        }
    }

    private fun done(yes: Boolean) {
        Telemetry.choose(this, yes)
        finish()
    }
}
