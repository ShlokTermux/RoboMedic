package com.msj.proj.one.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class LlamaEngine {

    companion object {
        init {
            System.loadLibrary("llama_android")
        }

        private val THINK_REGEX = Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE)

        private const val SYSTEM_PROMPT =
            "You are RoboMedic, a friendly medical & trash-carrying rover. " +
                "Never output reasoning tags. Keep responses ultra-short, funny, and direct."
    }

    private val mutex = Mutex()
    @Volatile
    var isLoaded: Boolean = false
        private set

    external fun nativeLoadModel(
        modelPath: String,
        systemPrompt: String,
        nCtx: Int,
        nThreads: Int,
        flashAttn: Boolean
    ): Boolean

    external fun nativeGenerate(
        userPrompt: String,
        nPredict: Int,
        temperature: Float,
        topP: Float,
        topK: Int,
        minP: Float,
        repeatPenalty: Float,
        repeatLastN: Int
    ): String

    external fun nativeUnload()

    suspend fun load(modelPath: String): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val ok = nativeLoadModel(
                modelPath = modelPath,
                systemPrompt = SYSTEM_PROMPT,
                nCtx = 1024,
                nThreads = 4,
                flashAttn = true
            )
            isLoaded = ok
            ok
        }
    }

    suspend fun generate(prompt: String, maxWords: Int = 15): String = withContext(Dispatchers.IO) {
        if (!isLoaded) return@withContext ""
        mutex.withLock {
            val raw = nativeGenerate(
                userPrompt = prompt,
                nPredict = 48,
                temperature = 0.7f,
                topP = 0.8f,
                topK = 20,
                minP = 0.0f,
                repeatPenalty = 1.15f,
                repeatLastN = 64
            )
            cleanAndCapOutput(raw, maxWords)
        }
    }

    suspend fun classifyIntent(utterance: String): String = withContext(Dispatchers.IO) {
        if (!isLoaded) return@withContext "GENERAL_CHAT"
        val prompt =
            "Classify this user command into ONE label only: " +
                "MED_REMINDER, FOLLOW_ME, STOP_FOLLOW, COME_HERE, THROW_TRASH, " +
                "WHAT_IS_THIS, CHECK_POSTURE, GENERAL_CHAT.\n" +
                "User: \"$utterance\"\nLabel:"
        val raw = generate(prompt, maxWords = 4).uppercase()
        when {
            raw.contains("MED_REMINDER") -> "MED_REMINDER"
            raw.contains("STOP_FOLLOW") -> "STOP_FOLLOW"
            raw.contains("FOLLOW_ME") -> "FOLLOW_ME"
            raw.contains("COME_HERE") -> "COME_HERE"
            raw.contains("THROW_TRASH") -> "THROW_TRASH"
            raw.contains("WHAT_IS_THIS") -> "WHAT_IS_THIS"
            raw.contains("CHECK_POSTURE") -> "CHECK_POSTURE"
            else -> "GENERAL_CHAT"
        }
    }

    fun unload() {
        isLoaded = false
        nativeUnload()
    }

    private fun cleanAndCapOutput(raw: String, maxWords: Int): String {
        val stripped = THINK_REGEX.replace(raw, "")
            .replace("<think>", "")
            .replace("</think>", "")
            .trim()
        if (stripped.isEmpty()) return ""
        val words = stripped.split(Regex("\\s+")).filter { it.isNotBlank() }
        return if (words.size > maxWords) {
            words.take(maxWords).joinToString(" ")
        } else {
            words.joinToString(" ")
        }
    }
}
