package com.msj.proj.one.vision

import android.graphics.Bitmap
import android.os.SystemClock
import org.tensorflow.lite.Delegate
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.nnapi.NnApiDelegate
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PersonDetector {

    data class Detection(
        val centerXNorm: Float, // 0.0 (left) to 1.0 (right)
        val heightNorm: Float,  // bounding box height fraction (0.0 to 1.0)
        val confidence: Float
    )

    data class DetectionResult(
        val bestPerson: Detection?,
        val latencyMs: Long,
        val delegateName: String
    )

    private var interpreter: Interpreter? = null
    private var activeDelegate: Delegate? = null
    private var delegateLabel: String = "CPU"
    private var inputWidth: Int = 448
    private var inputHeight: Int = 448
    private var modelFileRef: File? = null

    fun load(modelFile: File): Boolean {
        unload()
        if (!modelFile.exists()) return false
        modelFileRef = modelFile

        // 1. Try GPU Delegate
        if (tryInitWithDelegate(modelFile, "GPU")) return true
        // 2. Fallback to NNAPI Delegate
        if (tryInitWithDelegate(modelFile, "NNAPI")) return true
        // 3. Fallback to CPU
        return tryInitWithDelegate(modelFile, "CPU")
    }

    private fun tryInitWithDelegate(modelFile: File, mode: String): Boolean {
        return try {
            val options = Interpreter.Options().apply {
                setNumThreads(4)
            }
            var delegate: Delegate? = null
            when (mode) {
                "GPU" -> {
                    delegate = GpuDelegate()
                    options.addDelegate(delegate)
                }
                "NNAPI" -> {
                    delegate = NnApiDelegate()
                    options.addDelegate(delegate)
                }
            }
            val interp = Interpreter(modelFile, options)
            val shape = interp.getInputTensor(0).shape() // [1, H, W, 3]
            if (shape.size >= 3) {
                inputHeight = shape[1]
                inputWidth = shape[2]
            }
            interpreter = interp
            activeDelegate = delegate
            delegateLabel = mode
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun detectPerson(bitmap: Bitmap): DetectionResult {
        val interp = interpreter ?: return DetectionResult(null, 0L, "NONE")
        val startMs = SystemClock.elapsedRealtime()

        return try {
            val scaled = Bitmap.createScaledBitmap(bitmap, inputWidth, inputHeight, true)
            val inputBuffer = bitmapToUint8Buffer(scaled)

            // Standard TFLite EfficientDet-Lite output tensors:
            // 0: locations [1, N, 4] (ymin, xmin, ymax, xmax)
            // 1: classes   [1, N] (0.0 == person in COCO)
            // 2: scores    [1, N]
            // 3: count     [1]
            val outShape0 = interp.getOutputTensor(0).shape()
            val maxDetections = if (outShape0.size >= 2) outShape0[1] else 25

            val locations = Array(1) { Array(maxDetections) { FloatArray(4) } }
            val classes = Array(1) { FloatArray(maxDetections) }
            val scores = Array(1) { FloatArray(maxDetections) }
            val count = FloatArray(1)

            val outputs = mapOf(
                0 to locations,
                1 to classes,
                2 to scores,
                3 to count
            )

            interp.runForMultipleInputsOutputs(arrayOf(inputBuffer), outputs)

            val num = count[0].toInt().coerceIn(0, maxDetections)
            var best: Detection? = null

            for (i in 0 until num) {
                val cls = classes[0][i].toInt()
                val score = scores[0][i]
                if (cls == 0 && score >= 0.45f) {
                    val ymin = locations[0][i][0].coerceIn(0f, 1f)
                    val xmin = locations[0][i][1].coerceIn(0f, 1f)
                    val ymax = locations[0][i][2].coerceIn(0f, 1f)
                    val xmax = locations[0][i][3].coerceIn(0f, 1f)
                    val centerX = (xmin + xmax) * 0.5f
                    val height = (ymax - ymin).coerceAtLeast(0f)
                    if (best == null || score > best.confidence) {
                        best = Detection(centerX, height, score)
                    }
                }
            }

            val elapsed = SystemClock.elapsedRealtime() - startMs
            DetectionResult(best, elapsed, delegateLabel)
        } catch (_: Throwable) {
            // Fallback to CPU if delegate fails mid-frame
            if (delegateLabel != "CPU" && modelFileRef != null) {
                tryInitWithDelegate(modelFileRef!!, "CPU")
            }
            val elapsed = SystemClock.elapsedRealtime() - startMs
            DetectionResult(null, elapsed, delegateLabel)
        }
    }

    private fun bitmapToUint8Buffer(bitmap: Bitmap): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(inputWidth * inputHeight * 3)
        buffer.order(ByteOrder.nativeOrder())
        val pixels = IntArray(inputWidth * inputHeight)
        bitmap.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)
        for (px in pixels) {
            buffer.put(((px shr 16) and 0xFF).toByte())
            buffer.put(((px shr 8) and 0xFF).toByte())
            buffer.put((px and 0xFF).toByte())
        }
        buffer.rewind()
        return buffer
    }

    fun unload() {
        try {
            interpreter?.close()
        } catch (_: Exception) {
        }
        try {
            activeDelegate?.close()
        } catch (_: Exception) {
        }
        interpreter = null
        activeDelegate = null
        delegateLabel = "NONE"
    }
}
