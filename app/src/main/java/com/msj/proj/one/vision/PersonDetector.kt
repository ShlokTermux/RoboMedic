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
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun readTensorAsFloats(interp: Interpreter, idx: Int, buf: ByteBuffer): FloatArray {
        buf.rewind()
        val t = interp.getOutputTensor(idx)
        val n = t.numElements()
        val out = FloatArray(n)
        when (t.dataType()) {
            DataType.FLOAT32 -> {
                val fb = buf.asFloatBuffer()
                for (i in 0 until n) out[i] = fb.get(i)
            }
            DataType.INT32 -> {
                val ib = buf.asIntBuffer()
                for (i in 0 until n) out[i] = ib.get(i).toFloat()
            }
            DataType.UINT8 -> {
                val q = t.quantizationParams()
                val scale = if (q.scale == 0f) 1f else q.scale
                val zp = q.zeroPoint
                for (i in 0 until n) {
                    val u = buf.get(i).toInt() and 0xFF
                    out[i] = (u - zp) * scale
                }
            }
            DataType.INT8 -> {
                val q = t.quantizationParams()
                val scale = if (q.scale == 0f) 1f else q.scale
                val zp = q.zeroPoint
                for (i in 0 until n) {
                    val v = buf.get(i).toInt()
                    out[i] = (v - zp) * scale
                }
            }
            else -> {
                val fb = buf.asFloatBuffer()
                for (i in 0 until n) out[i] = fb.get(i)
            }
        }
        return out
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
            val buffers = HashMap<Int, ByteBuffer>()
            for (idx in 0 until outCount) {
                val t = interp.getOutputTensor(idx)
                val b = ByteBuffer.allocateDirect(t.numBytes()).order(ByteOrder.nativeOrder())
                buffers[idx] = b
                outputs[idx] = b
            }

            interp.runForMultipleInputsOutputs(arrayOf(inputBuffer), outputs)

            var locFloats: FloatArray? = null
            var cntVal = 0
            val twoDTensors = ArrayList<Pair<Int, FloatArray>>()

            for (idx in 0 until outCount) {
                val sh = interp.getOutputTensor(idx).shape()
                val arr = readTensorAsFloats(interp, idx, buffers[idx]!!)
                when {
                    sh.size == 3 && sh[2] == 4 -> locFloats = arr
                    sh.size == 1 && sh[0] == 1 -> cntVal = arr[0].toInt()
                    sh.size == 2 -> twoDTensors.add(idx to arr)
                }
            }

            val locs = locFloats ?: return DetectionResult(null, SystemClock.elapsedRealtime() - startMs, "ERR:noLoc")
            if (twoDTensors.size < 2) return DetectionResult(null, SystemClock.elapsedRealtime() - startMs, "ERR:no2D")

            val (idxA, arrA) = twoDTensors[0]
            val (idxB, arrB) = twoDTensors[1]
            val nameA = interp.getOutputTensor(idxA).name().lowercase()
            val nameB = interp.getOutputTensor(idxB).name().lowercase()

            val (classes, scores) = when {
                nameA.contains("score") || nameB.contains("class") || nameB.contains("categor") -> arrB to arrA
                nameB.contains("score") || nameA.contains("class") || nameA.contains("categor") -> arrA to arrB
                else -> {
                    val aIsScores = arrA.all { it in 0f..1.001f } &&
                        (arrA.size < 2 || arrA[0] >= arrA[1]) &&
                        arrB.any { it > 1.01f }
                    if (aIsScores) arrB to arrA else arrA to arrB
                }
            }

            val maxDet = minOf(classes.size, scores.size, locs.size / 4)
            val num = if (cntVal > 0) cntVal.coerceIn(0, maxDet) else maxDet
            var best: Detection? = null

            for (i in 0 until num) {
                val cls = classes[i].toInt()
                val score = scores[i]
                if (cls == 0 && score >= 0.35f) {
                    var ymin = locs[i * 4 + 0]
                    var xmin = locs[i * 4 + 1]
                    var ymax = locs[i * 4 + 2]
                    var xmax = locs[i * 4 + 3]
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
