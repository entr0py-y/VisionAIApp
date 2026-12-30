package com.visionaid.app.ui.face

import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.visionaid.app.data.face.FaceMemoryRepository
import com.visionaid.app.data.face.FaceQualityPolicy
import com.visionaid.app.data.face.FaceRecognitionManager
import com.visionaid.app.data.face.FaceSample
import com.visionaid.app.data.face.FaceSampleResult
import com.visionaid.app.util.TtsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import kotlin.math.abs

enum class AlignmentState {
    NO_FACE,
    TOO_FAR,
    TOO_CLOSE,
    TILTED,
    ALIGNED,
    CAPTURING,
    SUCCESS
}

/**
 * Head poses captured during enrollment. Sides are not named left/right because
 * the camera may be front- or back-facing; any side satisfies each stage.
 */
private enum class PoseStage(
    val guidance: String,
    val samplesNeeded: Int,
    val optional: Boolean,
    val matches: (yaw: Float, pitch: Float) -> Boolean
) {
    FRONT("Look straight at the camera", 2, false, { y, p -> abs(y) < 10f && abs(p) < 10f }),
    SIDE_A("Turn the head slightly to one side", 1, true, { y, p -> y in 10f..30f && abs(p) < 15f }),
    SIDE_B("Now turn slightly to the other side", 1, true, { y, p -> y in -30f..-10f && abs(p) < 15f }),
    PROFILE_A("Turn your head fully to one side, like looking at someone beside you", 1, true, { y, p -> abs(y) in 35f..70f && abs(p) < 20f }),
    PROFILE_B("Now turn fully to the other side", 1, true, { y, p -> abs(y) in 35f..70f && abs(p) < 20f }),
    UP("Tilt the chin up a little", 1, true, { y, p -> p in 7f..22f && abs(y) < 15f }),
    DOWN("Tilt the chin down a little", 1, true, { y, p -> p in -22f..-7f && abs(y) < 15f });
}

/** Enrollment progress; only touched on the main thread. */
private class EnrollmentProgress {
    var stageIndex = 0
    var stageSamples = 0
    var stageStartedAt = System.currentTimeMillis()
    var lastCaptureAt = 0L
    val samples = mutableListOf<FaceSample>()

    val stage: PoseStage? get() = PoseStage.entries.getOrNull(stageIndex)

    fun advance() {
        stageIndex++
        stageSamples = 0
        stageStartedAt = System.currentTimeMillis()
    }

    fun reset() {
        stageIndex = 0
        stageSamples = 0
        stageStartedAt = System.currentTimeMillis()
        lastCaptureAt = 0L
        samples.clear()
    }
}

/** Optional poses are skipped if the person can't reach them within this time. */
private const val OPTIONAL_STAGE_TIMEOUT_MS = 7000L
private const val MIN_CAPTURE_GAP_MS = 250L

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FaceEnrollmentScreen(
    personName: String,
    repository: FaceMemoryRepository,
    @Suppress("UNUSED_PARAMETER") recognitionManager: FaceRecognitionManager,
    ttsManager: TtsManager,
    vibrator: Vibrator,
    onEnrolled: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()

    var lensFacing by remember { mutableIntStateOf(CameraSelector.LENS_FACING_BACK) }
    var previewView by remember { mutableStateOf<PreviewView?>(null) }
    var alignmentState by remember { mutableStateOf(AlignmentState.NO_FACE) }
    var statusMessage by remember { mutableStateOf("Position face inside the frame") }
    var isSaving by remember { mutableStateOf(false) }
    var capturedCount by remember { mutableIntStateOf(0) }
    val totalSamples = remember { PoseStage.entries.sumOf { it.samplesNeeded } }

    val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
    val progress = remember { EnrollmentProgress() }

    // TTS guidance throttler
    var lastTtsTimestamp by remember { mutableLongStateOf(0L) }
    var lastSpokenText by remember { mutableStateOf("") }
    fun speakGuidance(text: String, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (force || (text != lastSpokenText && now - lastTtsTimestamp > 1500) || now - lastTtsTimestamp > 3500) {
            lastTtsTimestamp = now
            lastSpokenText = text
            ttsManager.speak(text)
        }
    }

    fun tick(ms: Long) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(ms)
        }
    }

    LaunchedEffect(Unit) {
        speakGuidance("Please position $personName's face inside the oval frame.", force = true)
    }

    val ovalColor by animateColorAsState(
        targetValue = when (alignmentState) {
            AlignmentState.ALIGNED, AlignmentState.CAPTURING, AlignmentState.SUCCESS -> Color(0xFF00E676)
            AlignmentState.TOO_FAR, AlignmentState.TOO_CLOSE, AlignmentState.TILTED -> Color(0xFFFFD600)
            else -> Color(0xFF40C4FF)
        },
        label = "ovalColor"
    )

    suspend fun finishEnrollment() {
        isSaving = true
        alignmentState = AlignmentState.CAPTURING
        statusMessage = "Saving $personName..."
        tick(140)
        val (success, message) = repository.enrollFromSamples(personName, progress.samples.toList())
        if (success) {
            alignmentState = AlignmentState.SUCCESS
            statusMessage = "$personName added successfully!"
            speakGuidance("$personName added to memory!", force = true)
            delay(1000)
            onEnrolled()
        } else {
            statusMessage = message
            speakGuidance(message, force = true)
            delay(2500)
            progress.reset()
            capturedCount = 0
            isSaving = false
            speakGuidance(PoseStage.FRONT.guidance, force = true)
        }
    }

    /** Handles one upright camera frame. Runs on the main thread; heavy work hops to Default. */
    suspend fun processFrame(frame: Bitmap) {
        if (isSaving) return
        val faces = repository.detectFaces(frame)
        if (faces.isEmpty()) {
            alignmentState = AlignmentState.NO_FACE
            statusMessage = "Looking for face..."
            return
        }

        val face = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }!!
        val box = face.boundingBox
        val faceWidthRatio = box.width() / frame.width.toFloat()
        val faceCenterX = box.centerX() / frame.width.toFloat()
        val faceCenterY = box.centerY() / frame.height.toFloat()

        when {
            faceWidthRatio < 0.20f -> {
                alignmentState = AlignmentState.TOO_FAR
                statusMessage = "Move a little closer"
                speakGuidance(statusMessage)
                return
            }
            faceWidthRatio > 0.78f -> {
                alignmentState = AlignmentState.TOO_CLOSE
                statusMessage = "Move slightly back"
                speakGuidance(statusMessage)
                return
            }
            abs(faceCenterX - 0.5f) > 0.22f || abs(faceCenterY - 0.5f) > 0.22f -> {
                alignmentState = AlignmentState.TILTED
                statusMessage = "Center face in the oval"
                return
            }
        }

        val stage = progress.stage ?: return
        val now = System.currentTimeMillis()

        if (!stage.matches(face.headEulerAngleY, face.headEulerAngleX)) {
            if (stage.optional && now - progress.stageStartedAt > OPTIONAL_STAGE_TIMEOUT_MS) {
                Log.i("FaceEnrollment", "Skipping optional pose ${stage.name}")
                progress.advance()
                progress.stage?.let { speakGuidance(it.guidance, force = true) }
                if (progress.stage == null) finishEnrollment()
                return
            }
            alignmentState = AlignmentState.TILTED
            statusMessage = stage.guidance
            speakGuidance(stage.guidance)
            return
        }

        if (now - progress.lastCaptureAt < MIN_CAPTURE_GAP_MS) return

        val result = withContext(Dispatchers.Default) {
            repository.buildSample(frame, face, FaceQualityPolicy.ENROLLMENT)
        }
        when (result) {
            is FaceSampleResult.Rejected -> {
                Log.d("FaceEnrollment", "Frame rejected: ${result.reason}")
                alignmentState = AlignmentState.TILTED
                statusMessage = result.guidance
                speakGuidance(result.guidance)
            }
            is FaceSampleResult.Ok -> {
                progress.samples.add(result.sample)
                progress.stageSamples++
                progress.lastCaptureAt = now
                capturedCount = progress.samples.size
                alignmentState = AlignmentState.ALIGNED
                tick(60)

                if (progress.stageSamples >= stage.samplesNeeded) {
                    progress.advance()
                    val next = progress.stage
                    if (next == null) {
                        finishEnrollment()
                    } else {
                        statusMessage = next.guidance
                        speakGuidance(next.guidance, force = true)
                    }
                }
            }
        }
    }

    // Rebind Camera whenever lensFacing (Front/Back) or previewView changes
    LaunchedEffect(lensFacing, previewView) {
        val pv = previewView ?: return@LaunchedEffect
        alignmentState = AlignmentState.NO_FACE
        statusMessage = "Position face inside the frame"
        isSaving = false
        progress.reset()
        capturedCount = 0

        val cameraProvider = withContext(Dispatchers.IO) {
            ProcessCameraProvider.getInstance(context).get()
        }

        val preview = Preview.Builder().build().also {
            it.setSurfaceProvider(pv.surfaceProvider)
        }

        val imageAnalyzer = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { analyzer ->
                analyzer.setAnalyzer(cameraExecutor) { imageProxy ->
                    if (isSaving) {
                        imageProxy.close()
                        return@setAnalyzer
                    }
                    val frame = try {
                        val rotation = imageProxy.imageInfo.rotationDegrees
                        val bitmap = imageProxy.toBitmap()
                        if (rotation != 0) {
                            val matrix = Matrix().apply { postRotate(rotation.toFloat(), bitmap.width / 2f, bitmap.height / 2f) }
                            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
                        } else {
                            bitmap
                        }
                    } catch (e: Exception) {
                        imageProxy.close()
                        return@setAnalyzer
                    }
                    // Keep the frame open until processed, so frames are handled one at a time.
                    coroutineScope.launch {
                        try {
                            processFrame(frame)
                        } catch (e: Exception) {
                            Log.w("FaceEnrollment", "Frame processing failed: ${e.message}")
                        } finally {
                            imageProxy.close()
                        }
                    }
                }
            }

        val cameraSelector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
        try {
            if (cameraProvider.hasCamera(cameraSelector)) {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(lifecycleOwner, cameraSelector, preview, imageAnalyzer)
                Log.i("FaceEnrollment", "Switched camera to lens: $lensFacing")
            }
        } catch (e: Exception) {
            Log.e("FaceEnrollment", "Camera binding failed: ${e.message}")
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            try {
                val cameraProvider = ProcessCameraProvider.getInstance(context).get()
                cameraProvider.unbindAll()
            } catch (e: Exception) {}
            cameraExecutor.shutdown()
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        // CameraX Preview View
        AndroidView(
            factory = { ctx ->
                PreviewView(ctx).also { pv ->
                    previewView = pv
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // Oval Viewfinder Mask Overlay
        Canvas(modifier = Modifier.fillMaxSize()) {
            val canvasWidth = size.width
            val canvasHeight = size.height

            val ovalWidth = canvasWidth * 0.72f
            val ovalHeight = canvasHeight * 0.48f
            val ovalLeft = (canvasWidth - ovalWidth) / 2f
            val ovalTop = (canvasHeight - ovalHeight) / 2f - 30.dp.toPx()

            val ovalPath = Path().apply {
                addOval(Rect(Offset(ovalLeft, ovalTop), Size(ovalWidth, ovalHeight)))
            }

            clipPath(ovalPath, clipOp = ClipOp.Difference) {
                drawRect(Color.Black.copy(alpha = 0.65f))
            }
        }

        // Oval Guide Border
        Box(
            modifier = Modifier
                .align(Alignment.Center)
                .offset(y = (-30).dp)
                .fillMaxWidth(0.72f)
                .fillMaxHeight(0.48f)
                .border(
                    width = if (alignmentState == AlignmentState.ALIGNED || alignmentState == AlignmentState.CAPTURING) 4.dp else 2.5.dp,
                    color = ovalColor,
                    shape = RoundedCornerShape(100)
                )
        )

        // Top Navigation Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 48.dp, start = 16.dp, end = 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .size(44.dp)
                    .background(Color.Black.copy(alpha = 0.5f), CircleShape)
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
            }

            Text(
                text = "Enroll: $personName",
                color = Color.White,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(20.dp))
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            )

            IconButton(
                onClick = {
                    lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                        CameraSelector.LENS_FACING_FRONT
                    } else {
                        CameraSelector.LENS_FACING_BACK
                    }
                },
                modifier = Modifier
                    .size(44.dp)
                    .background(Color.Black.copy(alpha = 0.5f), CircleShape)
            ) {
                Icon(Icons.Default.Cameraswitch, contentDescription = "Switch Camera", tint = Color.White)
            }
        }

        // Bottom Status Box
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 40.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Card(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = Color.Black.copy(alpha = 0.82f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (isSaving) {
                        CircularProgressIndicator(
                            color = Color(0xFF00E676),
                            strokeWidth = 3.dp,
                            modifier = Modifier.size(34.dp)
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                    }

                    Text(
                        text = statusMessage,
                        color = Color.White,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center
                    )

                    Spacer(modifier = Modifier.height(10.dp))
                    LinearProgressIndicator(
                        progress = { (capturedCount.toFloat() / totalSamples).coerceIn(0f, 1f) },
                        color = Color(0xFF00E676),
                        trackColor = Color.White.copy(alpha = 0.2f),
                        modifier = Modifier.fillMaxWidth().height(6.dp)
                    )

                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Captured $capturedCount of $totalSamples angles · keep the face well-lit",
                        color = Color.White.copy(alpha = 0.6f),
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}
