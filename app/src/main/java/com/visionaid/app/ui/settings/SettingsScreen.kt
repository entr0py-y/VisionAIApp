package com.visionaid.app.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.visionaid.app.data.remote.NetworkClient
import com.visionaid.app.data.remote.Personas
import com.visionaid.app.ui.common.Hairline
import com.visionaid.app.ui.common.FlatCard
import com.visionaid.app.ui.common.Morph
import com.visionaid.app.ui.common.ReadingRow
import com.visionaid.app.ui.common.SectionLabel
import com.visionaid.app.ui.common.Segmented
import com.visionaid.app.ui.common.morph
import com.visionaid.app.ui.home.HomeUiState
import com.visionaid.app.ui.theme.Vt
import com.visionaid.app.util.TtsManager

@Composable
fun SettingsScreen(
    uiState: HomeUiState,
    onThemeToggle: (Boolean) -> Unit,
    onSpeechRateChange: (Float) -> Unit,
    onPersonaChange: (String) -> Unit,
    onLogout: () -> Unit,
    ttsManager: TtsManager,
) {
    val c = Vt.colors
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .statusBarsPadding()
            .padding(horizontal = 24.dp)
            .padding(top = 48.dp, bottom = 24.dp)
            .navigationBarsPadding()
            .padding(bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(28.dp),
    ) {
        Text(
            "Settings", style = MaterialTheme.typography.displayLarge, color = c.display,
            modifier = Modifier.morph(Morph.TITLE, text = true).semantics { heading() },
        )

        Column {
            SectionLabel("AI engine")
            FlatCard(Modifier.fillMaxWidth()) {
            AiEngineCard()
            }
        }

        Column {
            SectionLabel("Voice")
            FlatCard(Modifier.fillMaxWidth()) {
            Text("Speaking speed  ${String.format("%.1f", uiState.speechRate)}×", style = MaterialTheme.typography.bodyMedium, color = c.text)
            Slider(
                value = uiState.speechRate,
                onValueChange = onSpeechRateChange,
                onValueChangeFinished = { ttsManager.speak("This is how fast I'll talk.") },
                valueRange = 0.5f..2.0f,
                steps = 14,
                colors = SliderDefaults.colors(thumbColor = c.text, activeTrackColor = c.text, inactiveTrackColor = c.paper, activeTickColor = c.background, inactiveTickColor = c.edge),
            )
            Spacer(Modifier.height(14.dp))
            Text("How Vision talks", style = MaterialTheme.typography.bodyMedium, color = c.text, modifier = Modifier.padding(bottom = 10.dp))
            Segmented(
                Personas.all, uiState.selectedPersona,
                { when (it) { "Friendly Companion" -> "Friendly"; "Direct Navigator" -> "Direct"; else -> "Calm" } },
                onPersonaChange,
            )
            }
        }

        Column {
            SectionLabel("Appearance")
            FlatCard(Modifier.fillMaxWidth()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .toggleable(value = uiState.isDarkTheme, role = Role.Switch, onValueChange = onThemeToggle),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Dark", style = MaterialTheme.typography.bodyMedium, color = c.text)
                    Text(if (uiState.isDarkTheme) "Moonshine" else "Sunlight", style = MaterialTheme.typography.bodySmall, color = c.muted)
                }
                Switch(
                    checked = uiState.isDarkTheme, onCheckedChange = null,
                    colors = SwitchDefaults.colors(checkedThumbColor = c.background, checkedTrackColor = c.text, uncheckedThumbColor = c.edge, uncheckedTrackColor = c.paper, uncheckedBorderColor = c.edge),
                )
            }
            }
        }

        Column {
            SectionLabel("Diagnostics")
            FlatCard(Modifier.fillMaxWidth()) {
            ReadingRow("Server", NetworkClient.baseUrl.removePrefix("https://").trimEnd('/'), uiState.serverOnline)
            Hairline()
            ReadingRow("Live updates", if (uiState.sseConnected) "Connected" else "Waiting", uiState.sseConnected)
            Hairline()
            ReadingRow("Distance", uiState.ultrasonicDistance?.takeIf { uiState.isMicOnline }?.let { "${it.toInt()} cm" } ?: "No reading", uiState.isMicOnline && uiState.ultrasonicDistance != null)
            Hairline()
            ReadingRow("Motion sensor", if (uiState.isMicOnline && uiState.pirMotion != null) (if (uiState.pirMotion) "Moving" else "Still") else "No reading", uiState.isMicOnline && uiState.pirMotion != null)
            }
        }

        Column {
            SectionLabel("Account")
            FlatCard(Modifier.fillMaxWidth()) {
            Text(if (uiState.currentUser != "User") "Signed in as ${uiState.currentUser}" else "Not signed in", style = MaterialTheme.typography.bodyMedium, color = c.text)
            if (uiState.currentUser != "User") {
                Spacer(Modifier.height(12.dp))
                OutlinedButton(onClick = onLogout, modifier = Modifier.heightIn(min = 48.dp)) { Text("Log out", color = c.danger) }
            }
            }
        }
    }
}
