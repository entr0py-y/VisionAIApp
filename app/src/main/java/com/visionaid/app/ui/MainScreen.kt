package com.visionaid.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Vibrator
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.Spring
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.ui.draw.clip
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.visionaid.app.data.face.FaceRecognitionManager
import com.visionaid.app.data.remote.AiPipeline
import com.visionaid.app.data.remote.HardwareIntakeEvent
import com.visionaid.app.data.remote.LocalHardwareHubService
import com.visionaid.app.data.remote.PipelineSettings
import com.visionaid.app.ui.auth.AuthModal
import com.visionaid.app.ui.chat.AiChatScreen
import com.visionaid.app.ui.chat.ChatEvent
import com.visionaid.app.ui.chat.ChatViewModel
import com.visionaid.app.ui.common.Hairline
import com.visionaid.app.ui.common.AbstractBackground
import com.visionaid.app.ui.common.ButtonShape
import com.visionaid.app.ui.common.MORPH_MILLIS
import com.visionaid.app.ui.common.TabChange
import com.visionaid.app.ui.common.PageOpen
import com.visionaid.app.ui.common.PageClose
import com.visionaid.app.ui.common.IosEasing
import com.visionaid.app.ui.common.TopBar
import com.visionaid.app.ui.common.tap
import com.visionaid.app.ui.common.LocalPageScope
import com.visionaid.app.ui.common.LocalSharedScope
import com.visionaid.app.ui.common.Morph
import com.visionaid.app.ui.common.morph
import com.visionaid.app.ui.face.PeopleScreen
import com.visionaid.app.ui.face.PeopleViewModel
import com.visionaid.app.ui.family.FamilyScreen
import com.visionaid.app.ui.family.FamilyViewModel
import com.visionaid.app.ui.home.HomeScreen
import com.visionaid.app.ui.home.HomeViewModel
import com.visionaid.app.ui.live.LiveFrame
import com.visionaid.app.ui.live.LiveScreen
import com.visionaid.app.ui.settings.HiddenScreen
import com.visionaid.app.ui.settings.SettingsScreen
import com.visionaid.app.ui.theme.Vt
import com.visionaid.app.ui.vision.VisionViewModel
import com.visionaid.app.util.SilentCameraManager
import com.visionaid.app.util.TtsManager
import kotlinx.coroutines.launch

private val Tabs = listOf("home" to "Home", "settings" to "Settings")

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun MainScreen(
    viewModel: HomeViewModel,
    chatViewModel: ChatViewModel,
    @Suppress("UNUSED_PARAMETER") visionViewModel: VisionViewModel,
    peopleViewModel: PeopleViewModel,
    familyViewModel: FamilyViewModel,
    ttsManager: TtsManager,
    recognitionManager: FaceRecognitionManager,
    vibrator: Vibrator,
) {
    val uiState by viewModel.uiState.collectAsState()
    val chatUiState by chatViewModel.uiState.collectAsState()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var screen by rememberSaveable { mutableStateOf("home") }
    var listenOnOpen by remember { mutableStateOf(false) }
    var chatFromTalk by remember { mutableStateOf(false) }
    val current = if (chatUiState.isOpen) "chat" else screen

    LaunchedEffect(uiState.speechRate) { ttsManager.setSpeechRate(uiState.speechRate) }

    BackHandler(enabled = uiState.showAuthModal) { viewModel.toggleAuthModal() }
    BackHandler(enabled = !uiState.showAuthModal && chatUiState.isOpen) { chatViewModel.closeChat() }
    BackHandler(enabled = !uiState.showAuthModal && !chatUiState.isOpen && screen != "home") { screen = "home" }

    LaunchedEffect(Unit) {
        chatViewModel.chatEvents.collect { event ->
            if (event is ChatEvent.TriggerNavigation) ttsManager.speak("Navigation to ${event.destination} requested.")
        }
    }

    // "What's in front of me?" from chat or the glasses: use the Live camera if it is running, else take
    // one focused photo with the phone camera.
    LaunchedEffect(Unit) {
        chatViewModel.cameraRequests.collect { prompt ->
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                ttsManager.speak("I need camera access. Open Live once and allow the camera, then ask again.")
                return@collect
            }
            val frame = LiveFrame.latest?.invoke()
                ?: runCatching { SilentCameraManager.captureFrameToTempFile(context, lifecycleOwner) }.getOrNull()
            if (frame != null) chatViewModel.analyzeLocalPhoneImage(frame, prompt)
            else ttsManager.speak("I couldn't take a photo just now. Try again in a moment.")
        }
    }

    // Triple tap on the glasses: open Family & SOS and send the alert.
    LaunchedEffect(Unit) {
        LocalHardwareHubService.hardwareEvents.collect { event ->
            if (event is HardwareIntakeEvent.SosTriggered) {
                chatViewModel.closeChat()
                screen = "family"
                familyViewModel.sendEmergencySos(context, uiState.currentUser)
            }
        }
    }

    val c = Vt.colors
    val homeAccents by animateFloatAsState(if (current == "home") 1f else 0f, tween(MORPH_MILLIS, easing = IosEasing), label = "accents")
    Box(Modifier.fillMaxSize()) {
        AbstractBackground(accents = { homeAccents })
        SharedTransitionLayout(Modifier.fillMaxSize()) {
            AnimatedContent(
                targetState = current,
                transitionSpec = {
                    val tabs = Tabs.map { it.first }
                    when {
                        initialState in tabs && targetState in tabs -> TabChange
                        targetState in tabs -> PageClose
                        else -> PageOpen
                    }
                },
                label = "screens",
            ) { shown ->
                CompositionLocalProvider(LocalSharedScope provides this@SharedTransitionLayout, LocalPageScope provides this) {
                    when (shown) {
                        "home" -> HomeScreen(
                            uiState = uiState,
                            onLogin = { if (uiState.currentUser != "User") screen = "settings" else viewModel.toggleAuthModal() },
                            onTalk = { chatFromTalk = true; listenOnOpen = true; chatViewModel.openChat() },
                            onOpen = { id -> if (id == "chat") { chatFromTalk = false; listenOnOpen = false; chatViewModel.openChat() } else screen = id },
                            onSecret = { screen = "brand" },
                        )
                        "settings" -> SettingsScreen(
                            uiState = uiState,
                            onThemeToggle = { viewModel.toggleDarkTheme(it) },
                            onSpeechRateChange = { viewModel.setSpeechRate(it) },
                            onPersonaChange = { viewModel.setPersona(it) },
                            onLogout = { viewModel.logout() },
                            ttsManager = ttsManager,
                        )
                        "brand" -> SubPage("brand", "Vision AID", onBack = { screen = "home" }) { HiddenScreen() }
                        "chat" -> AiChatScreen(
                            viewModel = chatViewModel,
                            fromTalk = chatFromTalk,
                            listenOnOpen = listenOnOpen,
                            onListenStarted = { listenOnOpen = false },
                            onClose = { chatViewModel.closeChat() },
                        )
                        "live" -> LiveScreen(
                            ttsManager = ttsManager,
                            vibrator = vibrator,
                            lastReply = chatUiState.messages.lastOrNull { it.sender == "ai" }?.text,
                            busy = chatUiState.isProcessing,
                            distanceCm = uiState.ultrasonicDistance?.takeIf { uiState.isMicOnline },
                            onDescribe = { b64, prompt -> chatViewModel.analyzeLocalPhoneImage(b64, prompt) },
                            onBack = { screen = "home" },
                        )
                        "people" -> SubPage("people", "People", onBack = { screen = "home" }) {
                            PeopleScreen(
                                viewModel = peopleViewModel,
                                recognitionManager = recognitionManager,
                                ttsManager = ttsManager,
                                vibrator = vibrator,
                                onClose = { screen = "home" },
                            )
                        }
                        "family" -> SubPage("family", "Family", onBack = { screen = "home" }) {
                            FamilyScreen(viewModel = familyViewModel, username = uiState.currentUser)
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = current == "home" || current == "settings",
            enter = fadeIn(tween(220, delayMillis = 100)),
            exit = fadeOut(tween(100)),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            QuietNav(selected = screen, onSelect = { screen = it })
        }

        if (uiState.showAuthModal) {
            AuthModal(
                uiState = uiState,
                onDismiss = { viewModel.toggleAuthModal() },
                onLogin = { user, pass -> viewModel.login(user, pass) },
                onSignup = { user, pass -> viewModel.signup(user, pass) },
            )
        }
    }
}

/** Bottom bar: icon and word, the one you're on sits on a light-orange pill that slides across. */
@Composable
private fun QuietNav(selected: String, onSelect: (String) -> Unit) {
    val c = Vt.colors
    Column(Modifier.fillMaxWidth().background(c.background).navigationBarsPadding()) {
        Hairline()
        BoxWithConstraints(Modifier.fillMaxWidth().height(72.dp).padding(horizontal = 24.dp, vertical = 10.dp)) {
            val cell = maxWidth / Tabs.size
            val index = Tabs.indexOfFirst { it.first == selected }.coerceAtLeast(0)
            val x by animateDpAsState(cell * index, spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 500f), label = "navPill")
            Box(
                Modifier
                    .offset(x = x)
                    .width(cell)
                    .fillMaxHeight()
                    .clip(ButtonShape)
                    .background(c.orangeSoft),
            )
            Row(Modifier.fillMaxSize()) {
                Tabs.forEach { (id, label) ->
                    val on = id == selected
                    Row(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .semantics { this.selected = on }
                            .tap(role = Role.Tab) { onSelect(id) },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        Icon(if (id == "home") Icons.Default.Home else Icons.Default.Settings, contentDescription = null, tint = if (on) c.accent else c.muted)
                        Spacer(Modifier.width(8.dp))
                        Text(label, style = MaterialTheme.typography.labelLarge, color = if (on) c.text else c.muted, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}

/** A Home card grows into this page; its title moves into the top bar. */
@Composable
private fun SubPage(id: String, title: String, onBack: () -> Unit, content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().morph(Morph.page(id), page = true)) {
        AbstractBackground()
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            TopBar(title, onBack)
            Box(Modifier.weight(1f).fillMaxWidth()) { content() }
        }
    }
}
