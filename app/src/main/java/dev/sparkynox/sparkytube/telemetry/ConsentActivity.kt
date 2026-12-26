package dev.sparkynox.sparkytube.telemetry

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.sparkynox.sparkytube.ui.SparkyTheme

class ConsentActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SparkyTheme {
                // people who already answered get only the thank-you note
                var note by remember { mutableStateOf(Telemetry.chosen(this) && !Telemetry.thanked(this)) }
                if (note) {
                    ThankYou()
                    return@SparkyTheme
                }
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
                        Button(onClick = { Telemetry.choose(this@ConsentActivity, true); if (Telemetry.thanked(this@ConsentActivity)) finish() else note = true }, Modifier.fillMaxWidth()) { Text("Accept") }
                        OutlinedButton(onClick = { Telemetry.choose(this@ConsentActivity, false); if (Telemetry.thanked(this@ConsentActivity)) finish() else note = true }, Modifier.fillMaxWidth()) { Text("Decline") }
                    }
                }
            }
        }
    }

    @Composable
    private fun ThankYou() {
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Thank you ❤️") },
            text = {
                Text(
                    "To everyone who kept using SparkyTube, even through my break: thank you, from the heart.\n\n" +
                        "I know there have been a lot of bugs, crashes and glitches. I'm back now, and I'll try my best to fix them.\n\n" +
                        "If you'd like to help the project, I may add optional support ads inside the app, or a support link " +
                        "if ads don't work out. Don't worry, it will never be forced.\n\n" +
                        "Every bug report and bit of feedback helps too. You'll find Feedback / Report at the bottom of Settings.\n\n" +
                        "Enjoy v2.9!\n— SparkyNox",
                    Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = { Telemetry.setThanked(this); finish() }) { Text("You're welcome") }
            },
        )
    }
}
