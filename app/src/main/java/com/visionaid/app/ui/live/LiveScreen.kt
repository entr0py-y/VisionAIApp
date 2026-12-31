package com.visionaid.app.ui.live

import android.Manifest
import kotlin.math.roundToInt
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraCharacteristics
import android.content.Context
import androidx.compose.ui.unit.sp
import com.visionaid.app.util.ObjectDetector
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.foundation.Canvas
import android.graphics.RectF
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
import com.visionaid.app.ui.common.MORPH_MILLIS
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

/** How much of the world, in metres, the upright picture covers top to bottom at one metre away. */
private fun viewHeightAtOneMetre(context: Context): Float = runCatching {
    val manager = context.getSystemService(CameraManager::class.java)
    val back = manager.cameraIdList.map { manager.getCameraCharacteristics(it) }
        .first { it.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
    back.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)!!.width /
        back.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)!![0]
}.getOrDefault(1.35f)

/** Usual heights in metres, used to guess a distance from how tall something looks. */
private val usualHeight = mapOf(
    "person" to 1.65f, "bicycle" to 1f, "car" to 1.5f, "motorcycle" to 1.1f, "bus" to 3f, "truck" to 3f,
    "train" to 3.5f, "dog" to 0.5f, "cat" to 0.3f, "horse" to 1.6f, "cow" to 1.4f, "chair" to 0.9f,
    "bench" to 0.85f, "couch" to 0.85f, "dining table" to 0.75f, "bed" to 0.6f, "potted plant" to 0.5f,
    "fire hydrant" to 0.7f, "stop sign" to 0.75f, "traffic light" to 0.9f, "toilet" to 0.75f,
    "suitcase" to 0.65f, "backpack" to 0.45f, "handbag" to 0.3f, "umbrella" to 0.8f, "sink" to 0.25f,
    "refrigerator" to 1.7f, "oven" to 0.85f, "microwave" to 0.3f, "tv" to 0.55f, "laptop" to 0.23f,
    "bottle" to 0.25f, "cup" to 0.1f, "cell phone" to 0.15f, "book" to 0.23f, "clock" to 0.3f, "vase" to 0.3f,
)

private fun spokenDistance(metres: Float) = when {
    metres < 0.75f -> "half a metre"
    metres < 1.25f -> "1 metre"
    metres < 2.75f -> "${((metres * 2).roundToInt() / 2f).toString().removeSuffix(".0")} metres"
    else -> "${metres.roundToInt()} metres"
}

/** Names what the detector sees and how far it is, one thing at a time, without chattering. */
private class Announcer(private val viewAtOneMetre: Float) {
    private val lastSaid = HashMap<String, Pair<Long, Float>>() // label to when and how far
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

    private class Seen(val label: String, val metres: Float?, val cutOff: Boolean, val ahead: Boolean, val tall: Float)

    /** Returns what to say, or null. Also buzzes when something is very close straight ahead. */
    fun next(found: List<ObjectDetector.Detection>, vibrator: Vibrator, maySpeak: Boolean): String? {
        val now = System.currentTimeMillis()
        val ranked = found.map { d ->
            val tall = d.box.height().coerceAtLeast(0.02f)
            Seen(
                label = d.label,
                metres = usualHeight[d.label]?.let { it / (tall * viewAtOneMetre) },
                // Running off the picture means it is bigger than it looks, so nearer than the guess.
                cutOff = d.box.top < 0.02f || d.box.bottom > 0.98f,
                ahead = d.box.centerX() in 0.35f..0.65f,
                tall = tall,
            )
        }.sortedBy { (it.metres ?: 5f) * (if (it.label in important) 1f else 2f) * (if (it.ahead) 1f else 1.5f) }

        if (ranked.any { it.ahead && ((it.metres ?: 9f) < 1f || it.tall > 0.6f) } && now - lastBuzz > 1500) {
            vibrator.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE))
            lastBuzz = now
        }
        if (!maySpeak || now - lastAny < 2200) return null
        // Said again after a while, or sooner if it has come much closer or gone much further.
        val pick = ranked.firstOrNull { seen ->
            val last = lastSaid[seen.label] ?: return@firstOrNull true
            now - last.first > 8000 || seen.metres != null && (seen.metres / last.second) !in 0.7f..1.4f
        } ?: return null
        lastSaid[pick.label] = now to (pick.metres ?: 1f)
        lastAny = now
        val thing = name(pick.label).replaceFirstChar { it.uppercase() }
        val far = pick.metres?.let { "${if (pick.cutOff) "under" else "about"} ${spokenDistance(it)}" }
        return listOfNotNull(thing, far).joinToString(", ") + "."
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
    var lastSpoken by remember { mutableStateOf("Point the phone ahead. I'll say what I see.") }
    val latestFrame = remember { AtomicReference<Bitmap?>(null) }
    val frameAt = remember { AtomicLong(0L) }
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            keepScreenOn = true // a screen that sleeps would silently stop the warnings
        }
    }
    val watching by rememberUpdatedState(speak && !busy)

    // The backup: the detector on the phone, used whenever the laptop doesn't answer.
    var backup by remember { mutableStateOf(false) }
    var detections by remember { mutableStateOf(emptyList<ObjectDetector.Detection>()) }
    var frameSize by remember { mutableStateOf(Size(3f, 4f)) }
    var hasDetector by remember { mutableStateOf(true) }
    val announcer = remember { Announcer(viewHeightAtOneMetre(context)) }

    // One frame at a time goes to the laptop. The next one is taken only after the last warning has
    // been spoken, so what is said is always about what the camera sees now. When the laptop doesn't
    // answer, the detector on the phone takes over and the laptop is tried again every few seconds.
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
                // The backup talks often, so it mustn't hold up the next try at the laptop.
                if (!watching || (!backup && ttsManager.isSpeaking)) continue
                val frame = latestFrame.get() ?: continue
                val started = SystemClock.elapsedRealtime()
                if (started - frameAt.get() > 1000) continue // the camera has stopped sending
                if (backup && started - sentAt < 5000) continue
                val look = fingerprint(frame)
                // A view that hasn't changed isn't sent over and over; it only uses up the plan.
                if (working == true && seen?.let { differs(it, look) } == false && started - sentAt < 6000) continue
                if (started - warnedAt > 15000) previous = "" // still there after a while: worth repeating
                sentAt = started
                val result = withContext(Dispatchers.IO) {
                    runCatching { Laptop.live(SilentCameraManager.encode(frame, maxDim = 512, quality = 60), previous) }
                }
                val warning = result.getOrNull()
                if (warning == null) {
                    // Silence must never be mistaken for an open path, so say what is watching now.
                    if (working != false && watching) {
                        vibrator.vibrate(VibrationEffect.createOneShot(400, VibrationEffect.DEFAULT_AMPLITUDE))
                        announce(
                            if (hasDetector) "Using basic live view. It can't see stairs, walls or doors."
                            else "Live view isn't working. I can't see right now.",
                        )
                    }
                    working = false
                    backup = hasDetector
                    if (!hasDetector) delay(3000)
                    continue
                }
                val resumed = when (working) { null -> "Live view is on. "; false -> "Full live view is back. "; true -> "" }
                working = true
                backup = false
                detections = emptyList()
                seen = look
                if (!watching) continue // paused, or asked something else, while waiting
                if (warning.say.isNotEmpty()) {
                    if (warning.urgent) vibrator.vibrate(VibrationEffect.createOneShot(150, VibrationEffect.DEFAULT_AMPLITUDE))
                    previous = warning.say
                    warnedAt = started
                }
                (resumed + warning.say).trim().takeIf { it.isNotEmpty() }?.let(::announce)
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
            var detector: ObjectDetector? = null // only touched on the worker
            worker.execute {
                detector = runCatching { ObjectDetector(context) }.getOrNull()
                hasDetector = detector != null
            }
            val main = ContextCompat.getMainExecutor(context)
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
            analysis.setAnalyzer(worker) { image ->
                try {
                    // About 8 checks a second when the phone is detecting by itself.
                    if (SystemClock.elapsedRealtime() - frameAt.get() < if (backup) 120 else 200) return@setAnalyzer
                    val raw = image.toBitmap()
                    val angle = image.imageInfo.rotationDegrees
                    val upright = if (angle != 0) Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(angle.toFloat()) }, true) else raw
                    latestFrame.set(upright)
                    frameAt.set(SystemClock.elapsedRealtime())
                    if (!backup) return@setAnalyzer
                    val found = runCatching { detector?.detect(upright) }.getOrNull().orEmpty()
                    val sentence = if (watching) announcer.next(found, vibrator, maySpeak = !ttsManager.isSpeaking) else null
                    main.execute {
                        if (!backup) return@execute
                        frameSize = Size(upright.width.toFloat(), upright.height.toFloat())
                        detections = found
                        if (sentence != null) {
                            lastSpoken = sentence
                            ttsManager.speakNext(sentence) // never cuts off the notice that the view changed
                        }
                    }
                } finally {
                    image.close()
                }
            }

            var camera: Camera? = null
            var provider: ProcessCameraProvider? = null
            val future = ProcessCameraProvider.getInstance(context)
            // Opening the camera takes a moment of the drawing thread, so it waits for the page to land.
            val start = Runnable {
                future.addListener({
                    provider = future.get().also {
                        it.unbindAll()
                        camera = it.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                    }
                }, main)
            }
            previewView.postDelayed(start, MORPH_MILLIS.toLong())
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
                previewView.removeCallbacks(start)
                provider?.unbind(preview, analysis)
                analysis.clearAnalyzer()
                worker.execute { detector?.close() }
                worker.shutdown()
            }
        }
    }

    Box(Modifier.fillMaxSize().morph(Morph.page("live"), page = true).background(Color.Black)) {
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
                if (backup) detections.forEach { d ->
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
                Text(when { busy -> "LOOKING…"; !speak -> "PAUSED"; backup -> "BASIC VIEW"; else -> "LAST SAID" }, style = MaterialTheme.typography.labelMedium, color = c.muted, modifier = Modifier.weight(1f))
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
