package com.visionaid.app.ui.live

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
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
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.visionaid.app.ui.common.Morph
import com.visionaid.app.ui.common.morph
import com.visionaid.app.ui.theme.Vt
import com.visionaid.app.util.ObjectDetector
import com.visionaid.app.util.SilentCameraManager
import com.visionaid.app.util.TtsManager
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/** Lets other parts of the app use the live camera's latest frame while this screen owns the camera. */
object LiveFrame {
    @Volatile var latest: (() -> String?)? = null
}

/** Speaks what the detector sees, without chattering: new things, nearby things, at most every 2 s. */
private class Announcer {
    private val lastSaid = HashMap<String, Long>()
    private var lastAny = 0L
    private var lastBuzz = 0L

    private val important = setOf(
        "person", "bicycle", "car", "motorcycle", "bus", "truck", "train", "dog", "cat", "horse", "cow",
        "chair", "bench", "couch", "dining table", "bed", "potted plant", "fire hydrant", "stop sign",
        "traffic light", "toilet", "suitcase", "backpack", "umbrella", "sink", "refrigerator", "tv",
    )

    private fun name(label: String) = when (label) {
        "dining table" -> "table"; "tv" -> "TV"; "cell phone" -> "phone"; "potted plant" -> "plant"
        "couch" -> "sofa"; "motorcycle" -> "motorbike"; else -> label
    }

    /** Returns a sentence to speak, or null. Also buzzes when something is very close straight ahead. */
    fun next(found: List<ObjectDetector.Detection>, vibrator: Vibrator): String? {
        val now = System.currentTimeMillis()
        val ranked = found.map { d ->
            val cx = d.box.centerX()
            val where = when { cx < 0.35f -> "on your left"; cx > 0.65f -> "on your right"; else -> "ahead" }
            val h = d.box.height()
            val near = when { h > 0.6f -> "very close"; h > 0.35f -> "close"; else -> null }
            val weight = (if (d.label in important) 2f else 1f) * (1f + h * 2f) * (if (where == "ahead") 1.5f else 1f)
            Triple(d, "${name(d.label).replaceFirstChar { it.uppercase() }} $where${near?.let { ", $it" } ?: ""}.", weight)
        }.filter { (d, _, _) -> d.label in important || d.box.height() > 0.35f }
            .sortedByDescending { it.third }

        if (ranked.any { (d, s, _) -> d.box.height() > 0.6f && s.contains("ahead") } && now - lastBuzz > 1500) {
            vibrator.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE))
            lastBuzz = now
        }
        if (now - lastAny < 2200) return null
        val pick = ranked.firstOrNull { (_, sentence, _) -> now - (lastSaid[sentence] ?: 0L) > 8000 } ?: return null
        lastSaid[pick.second] = now
        lastAny = now
        return pick.second
    }
}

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
    var detections by remember { mutableStateOf(emptyList<ObjectDetector.Detection>()) }
    var frameSize by remember { mutableStateOf(Size(3f, 4f)) }
    var lastSpoken by remember { mutableStateOf("Point the phone ahead. I'll say what I see.") }
    val latestFrame = remember { AtomicReference<Bitmap?>(null) }
    val previewView = remember { PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
    val announcer = remember { Announcer() }
    val speakNow by rememberUpdatedState(speak && !busy)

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
            val detector = runCatching { ObjectDetector(context) }.getOrNull()
            val worker = Executors.newSingleThreadExecutor()
            val main = ContextCompat.getMainExecutor(context)
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
            var lastRun = 0L
            analysis.setAnalyzer(worker) { image ->
                try {
                    val now = System.currentTimeMillis()
                    if (now - lastRun < 120) return@setAnalyzer // about 8 checks a second is plenty
                    lastRun = now
                    val raw = image.toBitmap()
                    val angle = image.imageInfo.rotationDegrees
                    val upright = if (angle != 0) Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(angle.toFloat()) }, true) else raw
                    latestFrame.set(upright)
                    val found = runCatching { detector?.detect(upright) }.getOrNull().orEmpty()
                    val sentence = if (speakNow) announcer.next(found, vibrator) else null
                    main.execute {
                        frameSize = Size(upright.width.toFloat(), upright.height.toFloat())
                        detections = found
                        if (sentence != null) {
                            lastSpoken = sentence
                            ttsManager.speak(sentence)
                        }
                    }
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
            if (detector == null) lastSpoken = "Live detection couldn't start on this phone. Describe still works."

            onDispose {
                previewView.setOnTouchListener(null)
                provider?.unbind(preview, analysis)
                analysis.clearAnalyzer()
                worker.execute { detector?.close() }
                worker.shutdown()
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        Box(Modifier.matchParentSize().morph(Morph.page("live")).background(Color.Black))
        if (hasCamera) {
            AndroidView({ previewView }, Modifier.fillMaxSize().semantics { contentDescription = "Camera view" })
            val measurer = rememberTextMeasurer()
            val boxColor = Color(0xFFFFFFFF)
            Canvas(Modifier.fillMaxSize()) {
                val scale = maxOf(size.width / frameSize.width, size.height / frameSize.height)
                val dx = (size.width - frameSize.width * scale) / 2f
                val dy = (size.height - frameSize.height * scale) / 2f
                fun map(r: RectF) = androidx.compose.ui.geometry.Rect(
                    r.left * frameSize.width * scale + dx, r.top * frameSize.height * scale + dy,
                    r.right * frameSize.width * scale + dx, r.bottom * frameSize.height * scale + dy,
                )
                detections.forEach { d ->
                    val rect = map(d.box)
                    drawRoundRect(boxColor, rect.topLeft, rect.size, CornerRadius(14f), style = Stroke(width = 2.dp.toPx()))
                    val text = measurer.measure(d.label, TextStyle(fontSize = 13.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, color = Color(0xFF111111)))
                    val tag = Offset(rect.left, (rect.top - text.size.height - 10f).coerceAtLeast(0f))
                    drawRoundRect(boxColor, tag, Size(text.size.width + 16f, text.size.height + 8f), CornerRadius(8f))
                    drawText(text, topLeft = tag + Offset(8f, 4f))
                }
            }
        } else {
            Column(
                Modifier.fillMaxSize().background(c.background).padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.Start,
            ) {
                Text("Live view needs the camera", style = MaterialTheme.typography.headlineMedium, color = c.text)
                Spacer(Modifier.height(12.dp))
                Text("It looks through the back camera and says what's around you. Nothing is recorded.", style = MaterialTheme.typography.bodyLarge, color = c.muted)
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
                Icon(if (speak) Icons.Default.VolumeUp else Icons.Default.VolumeOff, contentDescription = if (speak) "Stop speaking objects" else "Speak objects")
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
                Text(if (busy) "LOOKING…" else "LAST SAID", style = MaterialTheme.typography.labelMedium, color = c.muted, modifier = Modifier.weight(1f))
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
