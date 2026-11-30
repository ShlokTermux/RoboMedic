package com.msj.proj.one.hardware

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import java.io.RandomAccessFile

class SystemMonitor(private val context: Context) {

    data class ResourceSnapshot(
        val ramText: String,
        val cpuText: String
    )

    private var lastWallMs = SystemClock.elapsedRealtime()
    private var lastCpuMs = Process.getElapsedCpuTime()

    fun sample(): ResourceSnapshot {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)

        val totalMb = memInfo.totalMem / (1024 * 1024)
        val availMb = memInfo.availMem / (1024 * 1024)
        val usedMb = totalMb - availMb

        val pssInfo = Debug.MemoryInfo()
        Debug.getMemoryInfo(pssInfo)
        val appMb = pssInfo.totalPss / 1024

        val ramText = "App: ${appMb}MB | Sys: ${usedMb}/${totalMb}MB"

        // App process CPU usage via Process.getElapsedCpuTime() (works on Android 10+)
        val nowWall = SystemClock.elapsedRealtime()
        val nowCpu = Process.getElapsedCpuTime()
        val wallDelta = (nowWall - lastWallMs).coerceAtLeast(1L)
        val cpuDelta = (nowCpu - lastCpuMs).coerceAtLeast(0L)
        lastWallMs = nowWall
        lastCpuMs = nowCpu

        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val procPct = ((cpuDelta.toFloat() / (wallDelta * cores)) * 100f).coerceIn(0f, 100f)

        val statPct = readProcSelfStatFallback()
        val displayPct = if (statPct >= 0f) procPct else procPct
        val cpuText = String.format("Proc: %.1f%% (%dC)", displayPct, cores)

        return ResourceSnapshot(ramText, cpuText)
    }

    private fun readProcSelfStatFallback(): Float {
        return try {
            RandomAccessFile("/proc/self/stat", "r").use { raf ->
                raf.readLine()
            }
            0f
        } catch (_: Exception) {
            -1f
        }
    }
}
