package com.visionaid.app.data.face

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Describes the face-embedding model bundled in assets.
 * To swap models, drop the new .tflite into assets and change [FaceRecognitionManager.MODEL].
 * Input size, embedding size and (de)quantization are read from the model itself.
 */
data class FaceModelSpec(
    val assetName: String,
    /** Short stable id; part of the pipeline id stored with every profile. */
    val id: String,
    /** Pixel normalization: (value - mean) / std. */
    val mean: Float,
    val std: Float,
    /** Cosine score a probe must reach to match an enrolled pose (before auto-raising). */
    val baseThreshold: Float,
    /** Cap for the automatically raised threshold. */
    val maxThreshold: Float,
    /** Enrollment frames below this similarity to the person's average are discarded. */
    val minSampleConsistency: Float
)

/**
 * Five facial landmarks in source-image pixel coordinates.
 * "Left"/"right" are from the viewer's point of view (smaller x = left).
 */
data class FaceLandmarks5(
    val leftEye: PointF,
    val rightEye: PointF,
    val nose: PointF?,
    val mouthLeft: PointF?,
    val mouthRight: PointF?
) {
    val eyeDistance: Float get() = hypot(rightEye.x - leftEye.x, rightEye.y - leftEye.y)
}

/** Simple image statistics of the aligned face, used to reject unusable frames. */
data class AlignedFaceStats(
    /** Variance of the Laplacian over the central face region; low = blurry. */
    val sharpness: Float,
    /** Mean luminance 0..255 over the central face region. */
    val brightness: Float
)

class FaceRecognitionManager(context: Context) {

    private val tag = "FaceRecognition"
    private var interpreter: Interpreter? = null

    var inputSize: Int = DEFAULT_INPUT_SIZE
        private set
    var embeddingSize: Int = DEFAULT_EMBEDDING_SIZE
        private set
    private var inputType: DataType = DataType.FLOAT32
    private var inputScale = 1f
    private var inputZeroPoint = 0
    private var outputType: DataType = DataType.FLOAT32
    private var outputScale = 1f
    private var outputZeroPoint = 0

    companion object {
        const val DEFAULT_INPUT_SIZE = 112
        const val DEFAULT_EMBEDDING_SIZE = 512

        /**
         * The bundled embedding model: InsightFace ArcFace ResNet-50 trained on WebFace600K
         * (w600k_r50 from the buffalo_l pack), converted ONNX -> TFLite with float16 weights.
         * 512-d output, RGB input normalized to [-1, 1].
         * License: InsightFace pretrained models are for non-commercial research use only.
         */
        val MODEL = FaceModelSpec(
            assetName = "arcface_r50_w600k.tflite",
            id = "arcface-r50-w600k-512",
            mean = 127.5f,
            std = 127.5f,
            baseThreshold = 0.40f,
            maxThreshold = 0.60f,
            minSampleConsistency = 0.35f
        )

        /** Version of the alignment + embedding recipe. Bump when preprocessing changes. */
        private const val PREPROCESS_VERSION = "align5-flipfuse-v2"

        /**
         * Standard ArcFace 5-point template in 112x112 space:
         * viewer-left eye, viewer-right eye, nose tip, viewer-left mouth corner, viewer-right mouth corner.
         */
        private val TEMPLATE_112 = arrayOf(
            floatArrayOf(38.2946f, 51.6963f),
            floatArrayOf(73.5318f, 51.5014f),
            floatArrayOf(56.0252f, 71.7366f),
            floatArrayOf(41.5493f, 92.3655f),
            floatArrayOf(70.7299f, 92.2041f)
        )
    }

    /** Stored with each profile; embeddings from a different pipeline are not comparable. */
    val pipelineId: String = "${MODEL.id}/$PREPROCESS_VERSION"

    val isReady: Boolean get() { loader.join(); return interpreter != null }

    // The model is 87 MB. Loading it on the drawing thread froze the first screen, so it loads here,
    // and whatever needs it waits.
    private val loader = Thread({ load(context.applicationContext) }, "face-model").apply { start() }

    private fun load(context: Context) {
        try {
            val modelBuffer = loadModelFile(context, MODEL.assetName)
            val options = Interpreter.Options().apply { setNumThreads(4) }
            val interp = Interpreter(modelBuffer, options)

            val inTensor = interp.getInputTensor(0)
            val inShape = inTensor.shape() // [1, H, W, 3]
            if (inShape.size == 4) inputSize = inShape[1]
            inputType = inTensor.dataType()
            inTensor.quantizationParams().let {
                inputScale = it.scale
                inputZeroPoint = it.zeroPoint
            }

            val outTensor = interp.getOutputTensor(0)
            val outShape = outTensor.shape() // [1, D]
            embeddingSize = outShape.last()
            outputType = outTensor.dataType()
            outTensor.quantizationParams().let {
                outputScale = it.scale
                outputZeroPoint = it.zeroPoint
            }

            interpreter = interp
            Log.i(
                tag,
                "Loaded ${MODEL.assetName}: input=${inShape.contentToString()} $inputType, " +
                    "output=${outShape.contentToString()} $outputType, pipeline=$pipelineId"
            )
        } catch (e: Exception) {
            Log.e(tag, "Failed to load face model ${MODEL.assetName}: ${e.message}", e)
        }
    }

    private fun loadModelFile(context: Context, modelName: String): ByteBuffer {
        context.assets.openFd(modelName).use { fd ->
            FileInputStream(fd.fileDescriptor).use { stream ->
                return stream.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Alignment
    // ---------------------------------------------------------------------------------------

    /**
     * Warps the face onto the standard 5-point template with a least-squares similarity
     * transform (rotation + uniform scale + translation). Uses whichever of the nose and
     * mouth points are available; the two eyes are required.
     * Returns null if the landmarks are degenerate.
     */
    fun alignFace(source: Bitmap, landmarks: FaceLandmarks5): Bitmap? {
        val src = ArrayList<PointF>(5)
        val dst = ArrayList<FloatArray>(5)
        val scale = inputSize / 112f
        fun add(p: PointF?, templateIndex: Int) {
            if (p == null) return
            src.add(p)
            dst.add(floatArrayOf(TEMPLATE_112[templateIndex][0] * scale, TEMPLATE_112[templateIndex][1] * scale))
        }
        add(landmarks.leftEye, 0)
        add(landmarks.rightEye, 1)
        add(landmarks.nose, 2)
        add(landmarks.mouthLeft, 3)
        add(landmarks.mouthRight, 4)

        val n = src.size
        var pmx = 0f; var pmy = 0f; var qmx = 0f; var qmy = 0f
        for (i in 0 until n) {
            pmx += src[i].x; pmy += src[i].y
            qmx += dst[i][0]; qmy += dst[i][1]
        }
        pmx /= n; pmy /= n; qmx /= n; qmy /= n

        var sDot = 0f; var sCross = 0f; var sPP = 0f
        for (i in 0 until n) {
            val px = src[i].x - pmx; val py = src[i].y - pmy
            val qx = dst[i][0] - qmx; val qy = dst[i][1] - qmy
            sDot += px * qx + py * qy
            sCross += px * qy - py * qx
            sPP += px * px + py * py
        }
        if (sPP < 1f) return null

        val a = sDot / sPP
        val b = sCross / sPP
        val tx = qmx - (a * pmx - b * pmy)
        val ty = qmy - (b * pmx + a * pmy)

        val matrix = Matrix().apply {
            setValues(floatArrayOf(a, -b, tx, b, a, ty, 0f, 0f, 1f))
        }

        val aligned = Bitmap.createBitmap(inputSize, inputSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(aligned)
        canvas.drawColor(Color.BLACK)
        canvas.drawBitmap(source, matrix, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        return aligned
    }

    /**
     * Sharpness and brightness of the central face region of an aligned crop.
     * The region excludes the borders, where black fill from the warp would fake sharp edges.
     */
    fun measureAlignedFace(aligned: Bitmap): AlignedFaceStats {
        val w = aligned.width
        val h = aligned.height
        val pixels = IntArray(w * h)
        aligned.getPixels(pixels, 0, w, 0, 0, w, h)

        val x0 = (w * 0.25f).roundToInt(); val x1 = (w * 0.75f).roundToInt()
        val y0 = (h * 0.30f).roundToInt(); val y1 = (h * 0.88f).roundToInt()

        fun lum(x: Int, y: Int): Float {
            val p = pixels[y * w + x]
            return 0.299f * ((p shr 16) and 0xFF) + 0.587f * ((p shr 8) and 0xFF) + 0.114f * (p and 0xFF)
        }

        var lumSum = 0.0
        var lumCount = 0
        var lapSum = 0.0
        var lapSqSum = 0.0
        var lapCount = 0
        for (y in y0 until y1) {
            for (x in x0 until x1) {
                val c = lum(x, y)
                lumSum += c
                lumCount++
                if (x > 0 && y > 0 && x < w - 1 && y < h - 1) {
                    val lap = lum(x - 1, y) + lum(x + 1, y) + lum(x, y - 1) + lum(x, y + 1) - 4f * c
                    lapSum += lap
                    lapSqSum += lap * lap
                    lapCount++
                }
            }
        }
        val brightness = if (lumCount > 0) (lumSum / lumCount).toFloat() else 0f
        val sharpness = if (lapCount > 0) {
            val mean = lapSum / lapCount
            (lapSqSum / lapCount - mean * mean).toFloat()
        } else 0f
        return AlignedFaceStats(sharpness = sharpness, brightness = brightness)
    }

    // ---------------------------------------------------------------------------------------
    // Embeddings
    // ---------------------------------------------------------------------------------------

    /** Extracts an L2-normalized embedding from an already aligned face crop. */
    fun extractEmbedding(alignedFace: Bitmap): FloatArray? {
        loader.join()
        val interp = interpreter ?: run {
            Log.w(tag, "Interpreter not initialized")
            return null
        }

        return try {
            val input = if (alignedFace.width != inputSize || alignedFace.height != inputSize) {
                Bitmap.createScaledBitmap(alignedFace, inputSize, inputSize, true)
            } else {
                alignedFace
            }
            val inputBuffer = convertBitmapToByteBuffer(input)

            val raw = FloatArray(embeddingSize)
            if (outputType == DataType.FLOAT32) {
                val output = Array(1) { FloatArray(embeddingSize) }
                interp.run(inputBuffer, output)
                output[0].copyInto(raw)
            } else {
                val outBuffer = ByteBuffer.allocateDirect(embeddingSize).order(ByteOrder.nativeOrder())
                interp.run(inputBuffer, outBuffer)
                outBuffer.rewind()
                for (i in 0 until embeddingSize) {
                    val q = if (outputType == DataType.UINT8) outBuffer.get().toInt() and 0xFF else outBuffer.get().toInt()
                    raw[i] = (q - outputZeroPoint) * outputScale
                }
            }
            normalizeEmbedding(raw)
        } catch (e: Exception) {
            Log.e(tag, "Embedding extraction failed: ${e.message}", e)
            null
        }
    }

    /**
     * Flip-test fusion: averages the embeddings of the aligned face and its horizontal
     * mirror into a single, more stable embedding. One embedding per face means one
     * comparison per enrolled pose, which keeps the false-match rate under control.
     */
    fun extractFusedEmbedding(alignedFace: Bitmap): FloatArray? {
        val start = android.os.SystemClock.elapsedRealtime()
        val normal = extractEmbedding(alignedFace) ?: return null
        val mirrorMatrix = Matrix().apply {
            postScale(-1f, 1f, alignedFace.width / 2f, alignedFace.height / 2f)
        }
        val mirrored = Bitmap.createBitmap(alignedFace, 0, 0, alignedFace.width, alignedFace.height, mirrorMatrix, true)
        val flipped = extractEmbedding(mirrored) ?: return normal
        val fused = FloatArray(normal.size) { normal[it] + flipped[it] }
        Log.d(tag, "Fused embedding in ${android.os.SystemClock.elapsedRealtime() - start} ms")
        return normalizeEmbedding(fused)
    }

    /** Normalized mean of several embeddings of the same person. */
    fun computeCentroidEmbedding(embeddings: List<FloatArray>): FloatArray? {
        if (embeddings.isEmpty()) return null
        if (embeddings.size == 1) return embeddings[0].copyOf()
        val dim = embeddings[0].size
        val centroid = FloatArray(dim)
        for (emb in embeddings) {
            if (emb.size != dim) continue
            for (i in 0 until dim) centroid[i] += emb[i]
        }
        return normalizeEmbedding(centroid)
    }

    private fun convertBitmapToByteBuffer(bitmap: Bitmap): ByteBuffer {
        val isFloat = inputType == DataType.FLOAT32
        val bytesPerChannel = if (isFloat) 4 else 1
        val buffer = ByteBuffer.allocateDirect(inputSize * inputSize * 3 * bytesPerChannel)
        buffer.order(ByteOrder.nativeOrder())

        val pixels = IntArray(inputSize * inputSize)
        bitmap.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)

        for (value in pixels) {
            val channels = intArrayOf((value shr 16) and 0xFF, (value shr 8) and 0xFF, value and 0xFF)
            for (c in channels) {
                val normalized = (c - MODEL.mean) / MODEL.std
                when (inputType) {
                    DataType.FLOAT32 -> buffer.putFloat(normalized)
                    DataType.UINT8 -> {
                        val q = if (inputScale > 0f) (normalized / inputScale + inputZeroPoint).roundToInt() else c
                        buffer.put(q.coerceIn(0, 255).toByte())
                    }
                    else -> { // INT8
                        val q = if (inputScale > 0f) (normalized / inputScale + inputZeroPoint).roundToInt() else c - 128
                        buffer.put(q.coerceIn(-128, 127).toByte())
                    }
                }
            }
        }
        buffer.rewind()
        return buffer
    }

    fun normalizeEmbedding(vector: FloatArray): FloatArray {
        var sum = 0f
        for (v in vector) sum += v * v
        val norm = sqrt(sum)
        if (norm > 0) {
            for (i in vector.indices) vector[i] /= norm
        }
        return vector
    }

    /** Cosine similarity of two L2-normalized vectors (-1..1). Returns 0 if sizes differ. */
    fun cosineSimilarity(v1: FloatArray, v2: FloatArray): Float {
        if (v1.size != v2.size) return 0f
        var dot = 0f
        for (i in v1.indices) dot += v1[i] * v2[i]
        return dot
    }

    fun close() {
        loader.join()
        interpreter?.close()
        interpreter = null
    }
}
