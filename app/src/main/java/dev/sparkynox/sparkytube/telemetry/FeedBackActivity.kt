package dev.sparkynox.sparkytube.telemetry

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.sparkynox.sparkytube.ui.SparkyTheme
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class FeedbackActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { SparkyTheme { Form() } }
    }

    @Composable
    private fun Form() {
        var name by remember { mutableStateOf("") }
        var msg by remember { mutableStateOf("") }
        var shots by remember { mutableStateOf(emptyList<Uri>()) }
        var sending by remember { mutableStateOf(false) }
        val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(3)) { shots = it }

        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Feedback / Report", style = MaterialTheme.typography.headlineMedium)
                OutlinedTextField(name, { name = it.take(60) }, Modifier.fillMaxWidth(), label = { Text("Your name (optional)") }, singleLine = true)
                OutlinedTextField(msg, { msg = it.take(8000) }, Modifier.fillMaxWidth(), label = { Text("Message") }, minLines = 5)
                OutlinedButton(onClick = { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                    Text(if (shots.isEmpty()) "Add screenshots (optional)" else "${shots.size} screenshot(s) added")
                }
                Text("Your message is sent with the app version and phone model.", style = MaterialTheme.typography.bodySmall)
                Button(
                    enabled = msg.isNotBlank() && !sending,
                    onClick = {
                        sending = true
                        send(name, msg, shots) { ok ->
                            sending = false
                            Toast.makeText(this@FeedbackActivity, if (ok) "Sent, thank you" else "Couldn't send, try again later", Toast.LENGTH_LONG).show()
                            if (ok) finish()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (sending) "Sending…" else "Send") }
                TextButton(onClick = { startActivity(Intent(this@FeedbackActivity, ConsentActivity::class.java)) }) { Text("Analytics choice") }
            }
        }
    }

    private fun send(name: String, msg: String, shots: List<Uri>, done: (Boolean) -> Unit) {
        Thread {
            val ok = try {
                if (!Telemetry.ready) error("panel not set")
                val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                    .addFormDataPart("kind", "feedback")
                    .addFormDataPart("id", Telemetry.id(this))
                    .addFormDataPart("name", name)
                    .addFormDataPart("msg", msg)
                    .addFormDataPart("info", Telemetry.info(this))
                shots.forEachIndexed { i, uri ->
                    shrink(uri)?.let { body.addFormDataPart("shot", "$i.jpg", it.toRequestBody("image/jpeg".toMediaType())) }
                }
                val req = Request.Builder().url("${Telemetry.PANEL}/api/report").post(body.build()).build()
                Telemetry.http.newCall(req).execute().use { it.isSuccessful }
            } catch (_: Exception) {
                false
            }
            runOnUiThread { done(ok) }
        }.start()
    }

    // about 1600px jpeg, well under the server's 2 MB limit
    private fun shrink(uri: Uri): ByteArray? {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, size) }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (maxOf(size.outWidth, size.outHeight) / inSampleSize > 1600) inSampleSize *= 2
        }
        val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        return java.io.ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
    }
}
