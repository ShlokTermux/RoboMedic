package com.msj.proj.one.vision

import android.graphics.Bitmap
import android.os.SystemClock
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Delegate
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.nnapi.NnApiDelegate
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PersonDetector {

    data class Detection(
        val centerXNorm: Float,
        val heightNorm: Float,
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
    private var lastErr: String = ""

    fun load(modelFile: File): Boolean {
        unload()
        if (!modelFile.exists()) return false
        modelFileRef = modelFile
        if (tryInitWithDelegate(modelFile, "GPU")) return true
        if (tryInitWithDelegate(modelFile, "NNAPI")) return true
        return tryInitWithDelegate(modelFile, "CPU")
    }

    private fun tryInitWithDelegate(modelFile: File, mode: String): Boolean {
        return try {
            val options = Interpreter.Options().apply { setNumThreads(3) }
            var delegate: Delegate? = null
            when (mode) {
                "GPU" -> { delegate = GpuDelegate(); options.addDelegate(delegate) }
                "NNAPI" -> { delegate = NnApiDelegate(); options.addDelegate(delegate) }
            }
            val interp = Interpreter(modelFile, options)
            val shape = interp.getInputTensor(0).shape()
            if (shape.size >= 3) {
                inputHeight = shape[1]
                inputWidth = shape[2]
            }
            interpreter = interp
            activeDelegate = delegate
            delegateLabel = mode
            lastErr = ""
            true
        } catch (t: Throwable) {
            lastErr = t.message?.take(24) ?: "initErr"
            false
        }
    }

    fun detectPerson(bitmap: Bitmap): DetectionResult {
        val interp = interpreter ?: return DetectionResult(null, 0L, "NONE")
        val startMs = SystemClock.elapsedRealtime()

        return try {
            val scaled = Bitmap.createScaledBitmap(bitmap, inputWidth, inputHeight, true)
            val inTensor = interp.getInputTensor(0)
            val inputBuffer = if (inTensor.dataType() == DataType.FLOAT32) {
                bitmapToFloat32Buffer(scaled)
            } else {
                bitmapToUint8Buffer(scaled)
            }

            val outCount = interp.outputTensorCount
            val outputs = HashMap<Int, Any>()
            var locIdx = 0
            var clsIdx = 1
            var scrIdx = 2
            var cntIdx = 3
            var maxDet = 25

            for (idx in 0 until outCount) {
                val t = interp.getOutputTensor(idx)
                val sh = t.shape()
                val name = t.name().lowercase()
                when {
                    sh.size == 3 && sh[2] == 4 -> {
                        locIdx = idx
                        maxDet = sh[1]
                        outputs[idx] = Array(1) { Array(maxDet) { FloatArray(4) } }
                    }
                    sh.size == 1 && sh[0] == 1 -> {
                        cntIdx = idx
                        outputs[idx] = FloatArray(1)
                    }
                    sh.size == 2 -> {
                        maxDet = sh[1]
                        outputs[idx] = Array(1) { FloatArray(maxDet) }
                        if (name.contains("class") || name.contains("categor")) clsIdx = idx
                        else if (name.contains("score")) scrIdx = idx
                    }
                }
            }

            if (outputs.size < 4) {
                outputs[0] = Array(1) { Array(maxDet) { FloatArray(4) } }
                outputs[1] = Array(1) { FloatArray(maxDet) }
                outputs[2] = Array(1) { FloatArray(maxDet) }
                outputs[3] = FloatArray(1)
            }

            interp.runForMultipleInputsOutputs(arrayOf(inputBuffer), outputs)

            @Suppress("UNCHECKED_CAST")
            val locations = outputs[locIdx] as Array<Array<FloatArray>>
            @Suppress("UNCHECKED_CAST")
            val classes = outputs[clsIdx] as Array<FloatArray>
            @Suppress("UNCHECKED_CAST")
            val scores = outputs[scrIdx] as Array<FloatArray>
            val countArr = outputs[cntIdx] as FloatArray

            val num = countArr[0].toInt().coerceIn(0, maxDet)
            var best: Detection? = null

            for (i in 0 until num) {
                val cls = classes[0][i].toInt()
                val score = scores[0][i]
                if (cls == 0 && score >= 0.35f) {
                    var ymin = locations[0][i][0]
                    var xmin = locations[0][i][1]
                    var ymax = locations[0][i][2]
                    var xmax = locations[0][i][3]
                    if (ymax > 2f || xmax > 2f) {
                        ymin /= inputHeight
                        ymax /= inputHeight
                        xmin /= inputWidth
                        xmax /= inputWidth
                    }
                    ymin = ymin.coerceIn(0f, 1f)
                    xmin = xmin.coerceIn(0f, 1f)
                    ymax = ymax.coerceIn(0f, 1f)
                    xmax = xmax.coerceIn(0f, 1f)
                    val centerX = (xmin + xmax) * 0.5f
                    val height = (ymax - ymin).coerceAtLeast(0f)
                    if (best == null || score > best.confidence) {
                        best = Detection(centerX, height, score)
                    }
                }
            }

            val elapsed = SystemClock.elapsedRealtime() - startMs
            val tag = if (best != null) "$delegateLabel P:${(best.confidence * 100).toInt()}%" else "$delegateLabel NoP"
            DetectionResult(best, elapsed, tag)
        } catch (t: Throwable) {
            if (delegateLabel != "CPU" && modelFileRef != null) {
                tryInitWithDelegate(modelFileRef!!, "CPU")
            }
            val elapsed = SystemClock.elapsedRealtime() - startMs
            val errShort = (t.message ?: "err").take(18)
            DetectionResult(null, elapsed, "ERR:$errShort")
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

    private fun bitmapToFloat32Buffer(bitmap: Bitmap): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(inputWidth * inputHeight * 3 * 4)
        buffer.order(ByteOrder.nativeOrder())
        val pixels = IntArray(inputWidth * inputHeight)
        bitmap.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)
        for (px in pixels) {
            buffer.putFloat(((px shr 16) and 0xFF) / 255.0f)
            buffer.putFloat(((px shr 8) and 0xFF) / 255.0f)
            buffer.putFloat((px and 0xFF) / 255.0f)
        }
        buffer.rewind()
        return buffer
    }

    fun unload() {
        try { interpreter?.close() } catch (_: Exception) {}
        try { activeDelegate?.close() } catch (_: Exception) {}
        interpreter = null
        activeDelegate = null
        delegateLabel = "NONE"
    }
}
