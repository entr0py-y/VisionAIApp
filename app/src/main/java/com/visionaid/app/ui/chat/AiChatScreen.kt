package com.visionaid.app.ui.chat

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.visionaid.app.ui.common.AbstractBackground
import com.visionaid.app.ui.common.Hairline
import com.visionaid.app.ui.common.TopBar
import com.visionaid.app.ui.common.Morph
import com.visionaid.app.ui.common.morph
import com.visionaid.app.ui.theme.Vt

@Composable
fun AiChatScreen(
    viewModel: ChatViewModel,
    fromTalk: Boolean,
    listenOnOpen: Boolean,
    onListenStarted: () -> Unit,
    onClose: () -> Unit,
) {
    val uiState by viewModel.uiState.collectAsState()
    val listState = rememberLazyListState()
    val context = LocalContext.current
    val c = Vt.colors
    var inputText by remember { mutableStateOf("") }

    // Opened from "Talk to Vision": start listening once the morph has landed.
    LaunchedEffect(listenOnOpen) {
        if (listenOnOpen) {
            kotlinx.coroutines.delay(350)
            viewModel.startListening(context)
            onListenStarted()
        }
    }

    LaunchedEffect(uiState.messages.size, uiState.isProcessing) {
        val last = uiState.messages.size + if (uiState.isProcessing) 1 else 0
        if (last > 0) listState.animateScrollToItem(last - 1)
    }

    // One thing grows into this screen: the Chat card, or the Talk button into the input bar.
    Box(Modifier.fillMaxSize().morph(if (fromTalk) null else Morph.page("chat"), page = true)) {
        AbstractBackground()
        Column(Modifier.fillMaxSize().statusBarsPadding().imePadding().navigationBarsPadding()) {
            TopBar("Chat", onClose)
            Hairline()

            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (uiState.messages.isEmpty()) {
                    item(key = "empty") {
                        Column(Modifier.animateItem().padding(top = 24.dp)) {
                            Text("Ask anything.", style = MaterialTheme.typography.displayMedium, color = c.display)
                            Spacer(Modifier.height(8.dp))
                            Text("Say \"what's in front of me\" and I'll look through the camera.", style = MaterialTheme.typography.bodyLarge, color = c.muted)
                        }
                    }
                }
                items(uiState.messages, key = { it.id }) { message ->
                    Box(Modifier.animateItem()) { MessageBubble(message) }
                }
                if (uiState.isProcessing) item(key = "typing") { Box(Modifier.animateItem()) { TypingIndicator() } }
            }

            // Input bar. On Home it was the Talk button.
            Row(
                Modifier
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .fillMaxWidth()
                    .morph(if (fromTalk) Morph.TALK else null, page = true, reflow = true)
                    .clip(RoundedCornerShape(30.dp))
                    .background(c.surface)
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { viewModel.triggerCameraDirectly() }, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Default.CameraAlt, contentDescription = "Look through the camera", tint = c.text)
                }
                Box(Modifier.weight(1f).padding(horizontal = 4.dp), contentAlignment = Alignment.CenterStart) {
                    if (inputText.isEmpty()) Text("Ask something", style = MaterialTheme.typography.bodyLarge, color = c.muted)
                    BasicTextField(
                        value = inputText,
                        onValueChange = { inputText = it },
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = c.text),
                        cursorBrush = SolidColor(c.text),
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp).wrapContentHeight(Alignment.CenterVertically)
                            .semantics { contentDescription = "Message" },
                    )
                }
                if (inputText.isBlank()) {
                    MicButton(recording = uiState.isRecording) {
                        if (uiState.isRecording) viewModel.stopListening() else viewModel.startListening(context)
                    }
                } else {
                    FilledIconButton(
                        onClick = { val t = inputText.trim(); inputText = ""; viewModel.sendMessage(t) },
                        enabled = !uiState.isProcessing,
                        modifier = Modifier.size(48.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(containerColor = c.text, contentColor = c.background),
                    ) { Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send") }
                }
            }
        }
    }
}

@Composable
private fun MicButton(recording: Boolean, onClick: () -> Unit) {
    val c = Vt.colors
    val pulse = rememberInfiniteTransition(label = "mic")
    val scale by pulse.animateFloat(1f, if (recording) 1.12f else 1f, infiniteRepeatable(tween(650, easing = LinearEasing), RepeatMode.Reverse), label = "micScale")
    FilledIconButton(
        onClick = onClick,
        modifier = Modifier.size(48.dp).graphicsLayer { scaleX = scale; scaleY = scale },
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = if (recording) c.danger else c.text,
            contentColor = if (recording) c.onDanger else c.background,
        ),
    ) { Icon(if (recording) Icons.Default.Stop else Icons.Default.Mic, contentDescription = if (recording) "Stop listening" else "Talk") }
}

@Composable
fun MessageBubble(message: ChatMessage) {
    val c = Vt.colors
    val isUser = message.sender == "user"
    val bitmap = remember(message.imageUrl) {
        message.imageUrl?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching {
                val bytes = Base64.decode(raw.substringAfter(",", raw).trim(), Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start) {
        Column(
            Modifier
                .widthIn(max = 300.dp)
                .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = if (isUser) 20.dp else 6.dp, bottomEnd = if (isUser) 6.dp else 20.dp))
                .background(if (isUser) c.text else c.surface)
                .padding(14.dp)
                .then(if (!isUser) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier),
        ) {
            if (bitmap != null) {
                Image(
                    bitmap.asImageBitmap(), contentDescription = "Photo that was described", contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().height(180.dp).clip(RoundedCornerShape(14.dp)),
                )
                Spacer(Modifier.height(10.dp))
            }
            Text(message.text, style = MaterialTheme.typography.bodyLarge, color = if (isUser) c.background else c.text)
        }
    }
}

@Composable
fun TypingIndicator() {
    val c = Vt.colors
    val t = rememberInfiniteTransition(label = "typing")
    Row(
        Modifier.clip(RoundedCornerShape(20.dp)).background(c.surface).padding(horizontal = 16.dp, vertical = 14.dp)
            .semantics { contentDescription = "Vision is thinking" },
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        repeat(3) { i ->
            val a by t.animateFloat(0.25f, 1f, infiniteRepeatable(tween(520, delayMillis = i * 140, easing = LinearEasing), RepeatMode.Reverse), label = "dot$i")
            Box(Modifier.size(7.dp).clip(CircleShape).background(c.muted.copy(alpha = a)))
        }
    }
}
