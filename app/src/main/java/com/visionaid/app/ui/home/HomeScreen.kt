package com.visionaid.app.ui.home

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Sos
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.visionaid.app.ui.common.CardShape
import com.visionaid.app.ui.common.FlatCard
import com.visionaid.app.ui.common.Hairline
import com.visionaid.app.ui.common.IconBadge
import com.visionaid.app.ui.common.Morph
import com.visionaid.app.ui.common.PrimaryButton
import com.visionaid.app.ui.common.ReadingRow
import com.visionaid.app.ui.common.SectionLabel
import com.visionaid.app.ui.common.morph
import com.visionaid.app.ui.common.tap
import com.visionaid.app.ui.theme.Vt
import java.time.LocalTime

/** A place Home can open. Its card morphs into the page. */
data class Destination(val id: String, val title: String, val hint: String, val icon: ImageVector)

val HomeDestinations = listOf(
    Destination("live", "Live", "What's around you", Icons.Default.Visibility),
    Destination("chat", "Chat", "Type or talk", Icons.Default.ChatBubble),
    Destination("people", "People", "Faces I know", Icons.Default.Face),
    Destination("family", "Family", "SOS and contacts", Icons.Default.Sos),
)

private fun greeting(): String = when (LocalTime.now().hour) {
    in 5..11 -> "Good morning"
    in 12..16 -> "Good afternoon"
    else -> "Good evening"
}

@Composable
fun HomeScreen(
    uiState: HomeUiState,
    onLogin: () -> Unit,
    onTalk: () -> Unit,
    onOpen: (String) -> Unit,
    onSecret: () -> Unit,
) {
    val c = Vt.colors
    val loggedIn = uiState.currentUser != "User"

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .statusBarsPadding()
            .padding(horizontal = 24.dp)
            .padding(top = 12.dp)
            .navigationBarsPadding()
            .padding(bottom = 96.dp),
    ) {
        // Name and account
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            // Five quick taps on the name open the hidden page. No ripple, so it doesn't look like a button.
            Box(Modifier.weight(1f)) {
                Text(
                    "Vision AID",
                    style = MaterialTheme.typography.titleLarge,
                    color = c.text,
                    modifier = Modifier
                        .morph(Morph.pageTitle("brand"), text = true)
                        .tapTimes(5, onSecret)
                        .heightIn(min = 48.dp)
                        .wrapContentHeight(),
                )
            }
            if (loggedIn) {
                Box(
                    Modifier
                        .tap(label = "Account", shape = CircleShape, onClick = onLogin)
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(c.orangeSoft)
                        .semantics { contentDescription = "Signed in as ${uiState.currentUser}" },
                    contentAlignment = Alignment.Center,
                ) { Text(uiState.currentUser.take(1).uppercase(), style = MaterialTheme.typography.titleLarge, color = c.accent) }
            } else {
                Box(
                    Modifier
                        .tap(onClick = onLogin)
                        .heightIn(min = 44.dp)
                        .clip(com.visionaid.app.ui.common.ButtonShape)
                        .background(c.surface)
                        .padding(horizontal = 18.dp),
                    contentAlignment = Alignment.Center,
                ) { Text("Log in", style = MaterialTheme.typography.labelLarge, color = c.text) }
            }
        }

        Spacer(Modifier.height(36.dp))
        SectionLabel(greeting())
        Text(
            if (loggedIn) "Hi, ${uiState.currentUser}." else "Hi there.",
            style = MaterialTheme.typography.displayLarge,
            color = c.display,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.morph(Morph.TITLE, text = true).semantics { heading() },
        )
        Spacer(Modifier.height(8.dp))
        val glasses = uiState.isCamOnline || uiState.isMicOnline
        Text(
            if (glasses) "Glasses connected. I'm listening." else "Glasses not connected, so I'll use the phone.",
            style = MaterialTheme.typography.bodyLarge,
            color = c.muted,
        )

        Spacer(Modifier.height(28.dp))
        // The one main action. It grows into the chat's input bar.
        PrimaryButton(
            "Talk to Vision",
            onTalk,
            Modifier.fillMaxWidth().morph(Morph.TALK).heightIn(min = 64.dp),
            icon = Icons.Default.Mic,
        )

        Spacer(Modifier.height(28.dp))
        // Two by two, like big kiosk buttons.
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            HomeDestinations.chunked(2).forEach { pair ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    pair.forEach { d -> DestinationCard(d, Modifier.weight(1f)) { onOpen(d.id) } }
                }
            }
        }

        Spacer(Modifier.height(32.dp))
        SectionLabel("Right now")
        StatusCard(uiState)
    }
}

/** Calls [onDone] after [times] taps, each within a second and a half of the one before. */
@Composable
private fun Modifier.tapTimes(times: Int, onDone: () -> Unit): Modifier {
    val done by rememberUpdatedState(onDone)
    var count by remember { mutableIntStateOf(0) }
    var lastTapAt by remember { mutableLongStateOf(0L) }
    return clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
        val now = SystemClock.uptimeMillis()
        count = if (now - lastTapAt <= 1_500L) count + 1 else 1
        lastTapAt = now
        if (count >= times) {
            count = 0
            done()
        }
    }
}

@Composable
private fun DestinationCard(d: Destination, modifier: Modifier, onClick: () -> Unit) {
    val c = Vt.colors
    Column(
        modifier
            .morph(Morph.page(d.id))
            .tap(label = "Open ${d.title}", shape = CardShape, onClick = onClick)
            .clip(CardShape)
            .background(c.surface)
            .height(156.dp)
            .padding(18.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        IconBadge(d.icon)
        Spacer(Modifier.height(20.dp))
        Column {
            Text(
                d.title,
                style = MaterialTheme.typography.titleLarge,
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.morph(Morph.pageTitle(d.id), text = true),
            )
            Text(d.hint, style = MaterialTheme.typography.bodySmall, color = c.muted, maxLines = 2)
        }
    }
}

@Composable
private fun StatusCard(s: HomeUiState) {
    val server = when (s.serverOnline) { true -> "Connected"; false -> "Can't reach it"; null -> "Checking…" }
    // Never claim the way is clear: no reading means no reading.
    val distance = s.ultrasonicDistance?.takeIf { s.isMicOnline && it > 0f && it <= 400f }
    val distanceText = distance?.let { "${it.toInt()} cm ahead" } ?: "No reading"
    val motion = when {
        !s.isMicOnline || s.pirMotion == null -> "No reading"
        s.pirMotion -> "Something is moving"
        else -> "Nothing moving"
    }
    FlatCard(Modifier.fillMaxWidth(), padding = 0.dp) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 4.dp)) {
            ReadingRow("Server", server, s.serverOnline)
            Hairline()
            ReadingRow("Glasses camera", if (s.isCamOnline) "Connected" else "Not connected", s.isCamOnline)
            Hairline()
            ReadingRow("Glasses mic", if (s.isMicOnline) "Connected" else "Not connected", s.isMicOnline)
            Hairline()
            ReadingRow("Distance", distanceText, distance != null)
            Hairline()
            ReadingRow("Motion", motion, s.isMicOnline && s.pirMotion != null)
        }
    }
}
