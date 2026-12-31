package com.visionaid.app.ui.live

import android.Manifest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlin.math.abs
import java.util.concurrent.atomic.AtomicLong
import com.visionaid.app.data.remote.Laptop
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.Lifecycle
import android.os.SystemClock
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.MotionEvent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.visionaid.app.ui.common.Morph
import com.visionaid.app.ui.common.morph
import com.visionaid.app.ui.theme.Vt
import com.visionaid.app.util.SilentCameraManager
import com.visionaid.app.util.TtsManager
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/** Lets other parts of the app use the live camera's latest frame while this screen owns the camera. */
object LiveFrame {
    @Volatile var latest: (() -> String?)? = null
}

/** A tiny grey copy of a frame, enough to tell whether the view has changed. */
private fun fingerprint(frame: Bitmap): IntArray {
    val pixels = IntArray(16 * 16)
    Bitmap.createScaledBitmap(frame, 16, 16, true).getPixels(pixels, 0, 16, 0, 0, 16, 16)
    return IntArray(pixels.size) { i -> val p = pixels[i]; ((p shr 16 and 0xFF) + (p shr 8 and 0xFF) + (p and 0xFF)) / 3 }
}

private fun differs(a: IntArray, b: IntArray) = a.indices.sumOf { abs(a[it] - b[it]) } / a.size > 6

@SuppressLint("ClickableViewAccessibility")
@Composable
fun LiveScreen(
    ttsManager: TtsManager,
    vibrator: Vibrator,
    lastReply: String?,
    busy: Boolean,
    distanceCm: Float?,
    onDescribe: (base64: String, prompt: String) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val c = Vt.colors
    var hasCamera by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasCamera = it }

    var speak by remember { mutableStateOf(true) }
    var lastSpoken by remember { mutableStateOf("Point the phone ahead. I'll say what I see.") }
    val latestFrame = remember { AtomicReference<Bitmap?>(null) }
    val frameAt = remember { AtomicLong(0L) }
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            keepScreenOn = true // a screen that sleeps would silently stop the warnings
        }
    }
    val watching by rememberUpdatedState(speak && !busy)

    // One frame at a time goes to the laptop. The next one is taken only after the last warning has
    // been spoken, so what is said is always about what the camera sees now.
    LaunchedEffect(owner, hasCamera) {
        if (!hasCamera) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var previous = ""
            var warnedAt = 0L
            var seen: IntArray? = null
            var sentAt = 0L
            var working: Boolean? = null
            fun announce(sentence: String) {
                lastSpoken = sentence
                ttsManager.speak(sentence)
            }
            while (true) {
                delay(250)
                if (!watching || ttsManager.isSpeaking) continue
                val frame = latestFrame.get() ?: continue
                val started = SystemClock.elapsedRealtime()
                if (started - frameAt.get() > 1000) continue // the camera has stopped sending
                val look = fingerprint(frame)
                // A view that hasn't changed isn't sent over and over; it only uses up the plan.
                if (working == true && seen?.let { differs(it, look) } == false && started - sentAt < 6000) continue
                if (started - warnedAt > 15000) previous = "" // still there after a while: worth repeating
                val result = withContext(Dispatchers.IO) {
                    runCatching { Laptop.live(SilentCameraManager.encode(frame, maxDim = 512, quality = 60), previous) }
                }
                val warning = result.getOrNull()
                if (warning == null) {
                    // Silence must never be mistaken for an open path.
                    if (working != false && watching) {
                        vibrator.vibrate(VibrationEffect.createOneShot(400, VibrationEffect.DEFAULT_AMPLITUDE))
                        announce("Live view isn't working. I can't see right now.")
                    }
                    working = false
                    delay(3000)
                    continue
                }
                val resumed = when (working) { null -> "Live view is on. "; false -> "Live view is back. "; true -> "" }
                working = true
                seen = look
                sentAt = started
                if (!watching) continue // paused, or asked something else, while waiting
                val late = SystemClock.elapsedRealtime() - started > 4000
                val say = if (late) "" else warning.say
                if (say.isNotEmpty()) {
                    if (warning.urgent) vibrator.vibrate(VibrationEffect.createOneShot(150, VibrationEffect.DEFAULT_AMPLITUDE))
                    previous = say
                    warnedAt = started
                }
                (resumed + say).trim().takeIf { it.isNotEmpty() }?.let(::announce)
            }
        }
    }

    fun describe(prompt: String) {
        val frame = latestFrame.get() ?: return
        onDescribe(SilentCameraManager.encode(frame), prompt)
    }

    DisposableEffect(Unit) {
        LiveFrame.latest = { latestFrame.get()?.let { SilentCameraManager.encode(it) } }
        onDispose { LiveFrame.latest = null }
    }

    if (hasCamera) {
        DisposableEffect(owner) {
            val worker = Executors.newSingleThreadExecutor()
            val main = ContextCompat.getMainExecutor(context)
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
            analysis.setAnalyzer(worker) { image ->
                try {
                    if (SystemClock.elapsedRealtime() - frameAt.get() < 200) return@setAnalyzer
                    val raw = image.toBitmap()
                    val angle = image.imageInfo.rotationDegrees
                    latestFrame.set(if (angle != 0) Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(angle.toFloat()) }, true) else raw)
                    frameAt.set(SystemClock.elapsedRealtime())
                } finally {
                    image.close()
                }
            }

            var camera: Camera? = null
            var provider: ProcessCameraProvider? = null
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener({
                provider = future.get().also {
                    it.unbindAll()
                    camera = it.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                }
            }, main)
            // Tap anywhere to focus there; the camera also refocuses continuously by itself.
            previewView.setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_UP) {
                    val point = previewView.meteringPointFactory.createPoint(event.x, event.y)
                    camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
                }
                true
            }

            onDispose {
                previewView.setOnTouchListener(null)
                provider?.unbind(preview, analysis)
                analysis.clearAnalyzer()
                worker.shutdown()
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        Box(Modifier.matchParentSize().morph(Morph.page("live")).background(Color.Black))
        if (hasCamera) {
            AndroidView({ previewView }, Modifier.fillMaxSize().semantics { contentDescription = "Camera view" })
        } else {
            Column(
                Modifier.fillMaxSize().background(c.background).padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.Start,
            ) {
                Text("Live view needs the camera", style = MaterialTheme.typography.headlineMedium, color = c.text)
                Spacer(Modifier.height(12.dp))
                Text("It looks through the back camera and warns about what's ahead. Pictures are sent through your laptop to an online AI service, and the app doesn't save them.", style = MaterialTheme.typography.bodyLarge, color = c.muted)
                Spacer(Modifier.height(24.dp))
                Button(onClick = { askCamera.launch(Manifest.permission.CAMERA) }, modifier = Modifier.heightIn(min = 52.dp)) { Text("Allow camera") }
            }
        }

        // Top bar
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FilledIconButton(onClick = onBack, colors = IconButtonDefaults.filledIconButtonColors(containerColor = c.surface, contentColor = c.text), modifier = Modifier.size(48.dp)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
            Text(
                "Live", style = MaterialTheme.typography.headlineMedium, color = Color.White,
                modifier = Modifier.morph(Morph.pageTitle("live"), text = true),
            )
            Spacer(Modifier.weight(1f))
            FilledIconButton(
                onClick = { speak = !speak; if (!speak) ttsManager.stop() },
                colors = IconButtonDefaults.filledIconButtonColors(containerColor = c.surface, contentColor = c.text),
                modifier = Modifier.size(48.dp),
            ) {
                Icon(if (speak) Icons.Default.VolumeUp else Icons.Default.VolumeOff, contentDescription = if (speak) "Pause live view" else "Resume live view")
            }
        }

        // Bottom card: what was said last, and the two actions.
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(12.dp)
                .clip(RoundedCornerShape(26.dp))
                .background(c.surface)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(when { busy -> "LOOKING…"; !speak -> "PAUSED"; else -> "LAST SAID" }, style = MaterialTheme.typography.labelMedium, color = c.muted, modifier = Modifier.weight(1f))
                distanceCm?.takeIf { it > 0f && it <= 400f }?.let {
                    Text("${it.toInt()} cm ahead", style = MaterialTheme.typography.labelMedium, color = c.accent)
                }
            }
            // Whichever was said most recently: a detection, or Vision's answer to Describe / Read text.
            val replyOnOpen = remember { lastReply }
            var shown by remember { mutableStateOf(lastSpoken) }
            LaunchedEffect(lastReply) { if (!lastReply.isNullOrBlank() && lastReply != replyOnOpen) shown = lastReply }
            LaunchedEffect(lastSpoken) { if (lastSpoken.isNotBlank()) shown = lastSpoken }
            AnimatedContent(
                shown,
                transitionSpec = { fadeIn(androidx.compose.animation.core.tween(220, delayMillis = 90)) togetherWith fadeOut(androidx.compose.animation.core.tween(90)) },
                label = "said",
            ) { text ->
                Text(
                    text, style = MaterialTheme.typography.bodyLarge, color = c.text, maxLines = 4,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = { describe("Describe what is in front of me, nearest things first.") },
                    enabled = hasCamera && !busy,
                    modifier = Modifier.weight(1f).heightIn(min = 56.dp),
                ) { Text("Describe") }
                OutlinedButton(
                    onClick = { describe("Read any text you can see, exactly as written.") },
                    enabled = hasCamera && !busy,
                    modifier = Modifier.weight(1f).heightIn(min = 56.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, c.edge),
                ) { Text("Read text", color = c.text) }
            }
        }
    }
}
