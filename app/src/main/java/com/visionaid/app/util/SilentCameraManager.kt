package com.visionaid.app.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Base64
import android.util.Log
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import android.media.ExifInterface
import androidx.lifecycle.LifecycleOwner
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** Waits for a camera future without blocking a thread. */
suspend fun <T> ListenableFuture<T>.awaitResult(context: Context): T? = suspendCancellableCoroutine { cont ->
    addListener({
        val value = runCatching { get() }.getOrNull()
        if (cont.isActive) cont.resume(value)
    }, ContextCompat.getMainExecutor(context))
    cont.invokeOnCancellation { cancel(false) }
}

object SilentCameraManager {

    /**
     * Takes one sharp photo with the back camera and returns it as base64 JPEG (max 640 px).
     *
     * The camera streams frames for a moment first so exposure can settle, then focuses and meters
     * on the centre of the picture, and only then takes the photo. Before, it shot the instant the
     * camera opened, which often gave blurry or dark pictures.
     */
    suspend fun captureFrameToTempFile(context: Context, lifecycleOwner: LifecycleOwner): String? {
        val provider = ProcessCameraProvider.getInstance(context).awaitResult(context) ?: return null
        val imageCapture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setTargetResolution(Size(1280, 960))
            .build()
        // Only there to keep frames flowing while focus and exposure settle.
        var frames = 0
        val warmUp = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { it.setAnalyzer(ContextCompat.getMainExecutor(context)) { image -> frames++; image.close() } }

        return try {
            provider.unbindAll()
            val camera = provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, imageCapture, warmUp)
            withTimeoutOrNull(1200) { while (frames < 4) delay(30) }
            focusOnCentre(context, camera)
            takeJpeg(context, imageCapture)
        } catch (e: Exception) {
            Log.e("SilentCameraManager", "Camera capture failed", e)
            null
        } finally {
            provider.unbind(imageCapture, warmUp)
        }
    }

    /** Autofocus and auto-exposure on the middle of the frame. Fixed-focus cameras just skip it. */
    suspend fun focusOnCentre(context: Context, camera: Camera) {
        val point = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(0.5f, 0.5f)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(4, TimeUnit.SECONDS)
            .build()
        val result = withTimeoutOrNull(1500) { camera.cameraControl.startFocusAndMetering(action).awaitResult(context) }
        Log.d("SilentCameraManager", "Focus ${if (result?.isFocusSuccessful == true) "locked" else "not confirmed"}")
    }

    private suspend fun takeJpeg(context: Context, imageCapture: ImageCapture): String? {
        val file = File.createTempFile("temp_vision_", ".jpg", context.cacheDir)
        try {
            val saved = suspendCancellableCoroutine { cont ->
                imageCapture.takePicture(
                    ImageCapture.OutputFileOptions.Builder(file).build(),
                    ContextCompat.getMainExecutor(context),
                    object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(output: ImageCapture.OutputFileResults) { if (cont.isActive) cont.resume(true) }
                        override fun onError(exception: ImageCaptureException) {
                            Log.e("SilentCameraManager", "ImageCapture failed", exception)
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                )
            }
            return if (saved) encodeFile(file) else null
        } finally {
            file.delete()
        }
    }

    private fun encodeFile(file: File): String? {
        val bitmap = BitmapFactory.decodeFile(file.absolutePath) ?: return null
        val orientation = runCatching { ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED) }
            .getOrDefault(ExifInterface.ORIENTATION_UNDEFINED)
        val angle = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            ExifInterface.ORIENTATION_UNDEFINED -> 90f // back camera held upright
            else -> 0f
        }
        return encode(bitmap, angle)
    }

    /** Rotates, shrinks to 640 px on the long side and encodes as base64 JPEG for a fast upload. */
    fun encode(bitmap: Bitmap, rotation: Float = 0f, maxDim: Int = 640, quality: Int = 70): String {
        val rotated = if (rotation != 0f) Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(rotation) }, true) else bitmap
        val scale = maxDim.toFloat() / maxOf(rotated.width, rotated.height)
        val scaled = if (scale < 1f) Bitmap.createScaledBitmap(rotated, (rotated.width * scale).toInt(), (rotated.height * scale).toInt(), true) else rotated
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }
}
