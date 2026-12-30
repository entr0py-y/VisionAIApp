package com.visionaid.app.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Finds everyday objects (80 kinds: people, cars, chairs, dogs...) in camera frames, on the phone,
 * with no internet. Model: EfficientDet-Lite0 trained on COCO (TensorFlow, Apache 2.0).
 */
class ObjectDetector(context: Context) : Closeable {

    /** [box] is in 0..1 fractions of the upright frame. */
    data class Detection(val label: String, val score: Float, val box: RectF)

    private val interpreter: Interpreter
    private val labels: List<String>
    private val inputSize: Int
    private val quantized: Boolean
    private val input: ByteBuffer
    private val pixels: IntArray

    init {
        val model = context.assets.openFd("efficientdet_lite0.tflite").use { fd ->
            FileInputStream(fd.fileDescriptor).channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        }
        interpreter = Interpreter(model, Interpreter.Options().setNumThreads(4))
        val tensor = interpreter.getInputTensor(0)
        inputSize = tensor.shape()[1]
        quantized = tensor.dataType() == DataType.UINT8
        input = ByteBuffer.allocateDirect(inputSize * inputSize * 3 * if (quantized) 1 else 4).order(ByteOrder.nativeOrder())
        pixels = IntArray(inputSize * inputSize)
        labels = context.assets.open("coco_labels.txt").bufferedReader().readLines()
    }

    fun detect(frame: Bitmap, minScore: Float = 0.45f): List<Detection> {
        val scaled = Bitmap.createScaledBitmap(frame, inputSize, inputSize, true)
        scaled.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)
        input.rewind()
        for (p in pixels) {
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            if (quantized) {
                input.put(r.toByte()); input.put(g.toByte()); input.put(b.toByte())
            } else {
                input.putFloat((r - 127.5f) / 127.5f); input.putFloat((g - 127.5f) / 127.5f); input.putFloat((b - 127.5f) / 127.5f)
            }
        }
        input.rewind()

        // Outputs: boxes [1,N,4], two [1,N] lists (classes and scores), count [1]. Order varies by export.
        val outputs = HashMap<Int, Any>()
        var boxes: Array<Array<FloatArray>>? = null
        val lists = mutableListOf<Array<FloatArray>>()
        val count = FloatArray(1)
        for (i in 0 until interpreter.outputTensorCount) {
            val shape = interpreter.getOutputTensor(i).shape()
            outputs[i] = when {
                shape.size == 3 -> Array(1) { Array(shape[1]) { FloatArray(4) } }.also { boxes = it }
                shape.size == 2 && shape[1] > 1 -> Array(1) { FloatArray(shape[1]) }.also { lists += it }
                else -> count
            }
        }
        // Some exports give the count as [1], others as [1,1].
        for (i in 0 until interpreter.outputTensorCount) {
            if (outputs[i] === count && interpreter.getOutputTensor(i).shape().size == 2) outputs[i] = arrayOf(count)
        }
        interpreter.runForMultipleInputsOutputs(arrayOf(input), outputs)
        val found = boxes?.get(0) ?: return emptyList()
        if (lists.size < 2) return emptyList()
        // Standard export order is classes then scores. Check anyway: a class number can be above 1,
        // a score can't; class numbers are whole, scores usually aren't.
        fun FloatArray.overOne() = any { it > 1.001f }
        fun FloatArray.whole() = all { it == Math.floor(it.toDouble()).toFloat() }
        val a = lists[0][0]; val b = lists[1][0]
        val firstIsClasses = when {
            a.overOne() -> true
            b.overOne() -> false
            a.whole() && !b.whole() -> true
            b.whole() && !a.whole() -> false
            else -> true
        }
        val classes = if (firstIsClasses) lists[0][0] else lists[1][0]
        val scores = if (firstIsClasses) lists[1][0] else lists[0][0]
        val n = minOf(count[0].toInt().takeIf { it > 0 } ?: scores.size, scores.size)

        return (0 until n).mapNotNull { i ->
            val label = labels.getOrNull(classes[i].toInt())
            if (scores[i] < minScore || label == null || label == "???") return@mapNotNull null
            val (top, left, bottom, right) = found[i].map { it.coerceIn(0f, 1f) }
            Detection(label, scores[i], RectF(left, top, right, bottom))
        }
    }

    override fun close() = interpreter.close()
}
