package com.visionaid.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.google.gson.Gson
import com.visionaid.app.data.remote.EngineException
import com.visionaid.app.data.remote.Laptop
import com.visionaid.app.data.remote.PipelineSettings
import com.visionaid.app.ui.common.FlatCard
import com.visionaid.app.ui.common.Hairline
import com.visionaid.app.ui.common.ReadingRow
import com.visionaid.app.ui.common.SectionLabel
import com.visionaid.app.ui.theme.Vt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

private data class Spend(val usd: Double = 0.0, val answers: Int = 0, val inputTokens: Long = 0, val outputTokens: Long = 0)
private data class Usage(val since: String? = null, val total: Spend? = null, val today: Spend? = null)

private fun parse(json: String): Usage? =
    runCatching { Gson().fromJson(json, Usage::class.java) }.getOrNull()?.takeIf { it.total != null && it.today != null }

private fun dollars(value: Double) = "$" + String.format(Locale.US, if (value == 0.0 || value >= 1.0) "%.2f" else "%.4f", value)

private fun count(value: Long) = String.format(Locale.US, "%,d", value)

/** Opened by tapping "Vision AID" on Home five times: which AI answers, and what Claude has cost. */
@Composable
fun HiddenScreen() {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 12.dp)
            .navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(28.dp),
    ) {
        Column {
            SectionLabel("AI engine")
            FlatCard(Modifier.fillMaxWidth()) { AiEngineCard() }
        }
        Column {
            SectionLabel("Claude used")
            FlatCard(Modifier.fillMaxWidth()) { ClaudeSpend() }
        }
    }
}

@Composable
private fun ClaudeSpend() {
    val c = Vt.colors
    val lastReply by PipelineSettings.lastReply.collectAsState()
    var usage by remember { mutableStateOf(parse(PipelineSettings.usageSeen)) }
    var problem by remember { mutableStateOf("") }

    // Ask the laptop on opening, and again after each new answer.
    LaunchedEffect(lastReply) {
        try {
            val json = withContext(Dispatchers.IO) { Laptop.usage() }
            val fresh = parse(json) ?: throw EngineException("The laptop sent no totals. Restart its server")
            PipelineSettings.usageSeen = json
            usage = fresh
            problem = ""
        } catch (e: Exception) {
            problem = (e as? EngineException)?.message ?: "Couldn't read the totals"
        }
    }

    val seen = usage
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (seen?.total != null && seen.today != null) {
            val since = runCatching { LocalDate.parse(seen.since).format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US)) }.getOrNull()
            Text(dollars(seen.total.usd), style = MaterialTheme.typography.displayLarge, color = c.text)
            Text(since?.let { "since $it" } ?: "in total", style = MaterialTheme.typography.bodyMedium, color = c.muted)
            ReadingRow("Today", dollars(seen.today.usd), dot = false)
            Hairline()
            ReadingRow("Answers", count(seen.total.answers.toLong()), dot = false)
            Hairline()
            ReadingRow("Tokens in", count(seen.total.inputTokens), dot = false)
            Hairline()
            ReadingRow("Tokens out", count(seen.total.outputTokens), dot = false)
        }
        if (problem.isNotBlank()) {
            Text(
                if (seen == null) "$problem." else "$problem. These are the last totals seen.",
                style = MaterialTheme.typography.bodyMedium, color = c.text,
            )
        }
        Text(
            "Valued at Claude's API prices. With your Claude login you aren't charged per answer; it counts against your plan's limits.",
            style = MaterialTheme.typography.bodySmall, color = c.muted,
        )
    }
}
