package com.msj.proj.one.storage

import android.content.Context
import android.os.Environment
import java.io.File

class StorageManager(private val context: Context) {

    companion object {
        const val DIR_ROOT = "RoboMedic"
        const val DIR_QWEN = "1_qwen3_0.6b_q4km_gguf"
        const val DIR_LLAMA = "2_llama_cpp"
        const val DIR_EFFICIENTDET = "3_efficientdet_lite2_int8"
        const val DIR_ARDUINO = "4_arduino_code"
        const val DIR_LOGS = "5_logs_and_data"
        const val DIR_VOSK = "6_vosk_en_in"

        const val QWEN_MODEL_NAME = "qwen3-0.6b-q4_k_m.gguf"
        const val EFFICIENTDET_MODEL_NAME = "efficientdet_lite2_int8.tflite"
        const val ARDUINO_INO_NAME = "robo_medic.ino"
        const val STT_KEY_FILE = "gemini_stt_key.txt"
    }

    fun getBaseDir(): File {
        val publicDocs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        val publicRoot = File(publicDocs, DIR_ROOT)
        return try {
            if (!publicRoot.exists()) {
                publicRoot.mkdirs()
            }
            if (publicRoot.exists() && publicRoot.canWrite()) {
                publicRoot
            } else {
                fallbackAppDir()
            }
        } catch (_: Exception) {
            fallbackAppDir()
        }
    }

    private fun fallbackAppDir(): File {
        val appDocs = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir
        val root = File(appDocs, DIR_ROOT)
        if (!root.exists()) {
            root.mkdirs()
        }
        return root
    }

    fun ensureFolderStructure(): File {
        val base = getBaseDir()
        listOf(DIR_QWEN, DIR_LLAMA, DIR_EFFICIENTDET, DIR_ARDUINO, DIR_LOGS, DIR_VOSK).forEach { sub ->
            val dir = File(base, sub)
            if (!dir.exists()) {
                dir.mkdirs()
            }
        }
        copyBundledArduinoAsset(File(base, "$DIR_ARDUINO/$ARDUINO_INO_NAME"))
        writeLlamaConfigJson(File(base, "$DIR_LLAMA/llama_config.json"))
        ensureSttKeyFile(File(base, STT_KEY_FILE))
        return base
    }

    fun getQwenModelFile(): File {
        val base = getBaseDir()
        val dir = File(base, DIR_QWEN)
        // Accept exact name or any .gguf in that folder
        val exact = File(dir, QWEN_MODEL_NAME)
        if (exact.exists()) return exact
        val found = dir.listFiles()?.firstOrNull { it.extension.equals("gguf", ignoreCase = true) }
        return found ?: exact
    }

    fun getEfficientDetModelFile(): File {
        val base = getBaseDir()
        val dir = File(base, DIR_EFFICIENTDET)
        val exact = File(dir, EFFICIENTDET_MODEL_NAME)
        if (exact.exists()) return exact
        val found = dir.listFiles()?.firstOrNull { it.extension.equals("tflite", ignoreCase = true) }
        return found ?: exact
    }

    fun getLogsDir(): File = File(getBaseDir(), DIR_LOGS).apply { if (!exists()) mkdirs() }

    fun getSttApiKey(): String {
        val f = File(getBaseDir(), STT_KEY_FILE)
        ensureSttKeyFile(f)
        return try {
            f.readLines().firstOrNull { it.trim().isNotEmpty() && !it.trim().startsWith("#") }?.trim().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private fun ensureSttKeyFile(dest: File) {
        try {
            if (!dest.exists()) {
                dest.parentFile?.mkdirs()
                dest.writeText("PASTE_YOUR_GEMINI_STT_KEY_HERE\n")
            }
        } catch (_: Exception) {}
    }

    fun getVoskModelDir(): File {
        val dir = File(getBaseDir(), DIR_VOSK).apply { if (!exists()) mkdirs() }
        if (File(dir, "conf").exists() || File(dir, "am").exists()) return dir
        val sub = dir.listFiles()?.firstOrNull {
            it.isDirectory && (File(it, "conf").exists() || File(it, "am").exists())
        }
        return sub ?: dir
    }

    fun getArduinoExportFile(): File = File(getBaseDir(), "$DIR_ARDUINO/$ARDUINO_INO_NAME")

    fun readBundledArduinoCode(): String {
        return try {
            context.assets.open(ARDUINO_INO_NAME).bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            "// Error reading robo_medic.ino asset: ${e.message}"
        }
    }

    fun copyBundledArduinoAsset(dest: File): Boolean {
        return try {
            if (!dest.exists()) {
                dest.parentFile?.mkdirs()
                context.assets.open(ARDUINO_INO_NAME).use { input ->
                    dest.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun writeLlamaConfigJson(dest: File) {
        try {
            if (!dest.exists()) {
                dest.parentFile?.mkdirs()
                val json = """
                    {
                      "model": "Qwen3-0.6B-Q4_K_M.gguf",
                      "enable_thinking": false,
                      "reasoning_budget": 0,
                      "temperature": 0.7,
                      "top_p": 0.8,
                      "top_k": 20,
                      "min_p": 0.0,
                      "repeat_penalty": 1.15,
                      "repeat_last_n": 64,
                      "n_ctx": 1024,
                      "n_predict": 48,
                      "n_threads": 3,
                      "flash_attn": true
                    }
                """.trimIndent()
                dest.writeText(json)
            }
        } catch (_: Exception) {
        }
    }
}
