package com.visionaid.app.ui.settings

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.visionaid.app.data.remote.AiPipeline
import com.visionaid.app.data.remote.EngineException
import com.visionaid.app.data.remote.Laptop
import com.visionaid.app.data.remote.PipelineSettings
import com.visionaid.app.ui.common.PrimaryButton
import com.visionaid.app.ui.common.Segmented
import com.visionaid.app.ui.common.SmoothEasing
import com.visionaid.app.ui.theme.Vt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun AiEngineCard() {
    val scope = rememberCoroutineScope()
    val c = Vt.colors
    val engine by PipelineSettings.active.collectAsState()
    val lastReply by PipelineSettings.lastReply.collectAsState()
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    // Shared by both laptop engines, so it survives switching between them.
    var address by remember { mutableStateOf(PipelineSettings.laptopAddress) }
    var key by remember { mutableStateOf("") }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Segmented(AiPipeline.entries, engine, { it.label }, { PipelineSettings.pipeline = it; status = "" })

        AnimatedContent(
            engine,
            transitionSpec = { (fadeIn(tween(220, 80)) togetherWith fadeOut(tween(120))).using(SizeTransform(clip = false) { _, _ -> tween(300, easing = SmoothEasing) }) },
            label = "engine",
        ) { shown ->
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!shown.onLaptop) {
                    Text("Runs on the Vision AID cloud server. Always available, nothing to set up.", style = MaterialTheme.typography.bodyMedium, color = c.muted)
                    return@Column
                }
                val who = if (shown == AiPipeline.CLAUDE) "your Claude login" else "your Google account"
                Text(
                    "Runs on your laptop with $who. Works while the laptop is on, on the same Wi-Fi, and running the laptop server.",
                    style = MaterialTheme.typography.bodyMedium, color = c.muted,
                )
                val savedKey = PipelineSettings.laptopKey
                OutlinedTextField(
                    value = address,
                    onValueChange = { address = it; status = "" },
                    label = { Text("Laptop address") },
                    placeholder = { Text("192.168.1.34") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = key,
                    onValueChange = { key = it; status = "" },
                    label = { Text("Access key") },
                    placeholder = { Text(if (savedKey.isNotBlank()) "Saved" else "Shown on the laptop") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                PrimaryButton(
                    if (busy) "Checking…" else "Save and connect",
                    {
                        PipelineSettings.laptopAddress = address
                        if (key.isNotBlank()) PipelineSettings.laptopKey = key
                        key = ""
                        busy = true
                        status = "Checking…"
                        scope.launch {
                            status = withContext(Dispatchers.IO) {
                                try { Laptop.check(shown) }
                                catch (e: EngineException) { e.message ?: "That didn't work." }
                                catch (e: Exception) { "That didn't work. Try again." }
                            }
                            busy = false
                        }
                    },
                    Modifier.fillMaxWidth(),
                    enabled = !busy && address.isNotBlank() && (key.isNotBlank() || savedKey.isNotBlank()),
                )
                if (!PipelineSettings.canStoreKeys) {
                    Text("This phone couldn't open its secure storage, so the key can't be saved.", style = MaterialTheme.typography.bodySmall, color = c.danger)
                }
                val line = status.ifBlank { lastReply }
                if (line.isNotBlank()) {
                    Text(line, style = MaterialTheme.typography.bodyMedium, color = c.text, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                Text("When the laptop can't answer, Groq answers instead.", style = MaterialTheme.typography.bodySmall, color = c.muted)
            }
        }
    }
}
