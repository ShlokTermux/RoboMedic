package com.msj.proj.one.logic

import com.msj.proj.one.ai.LlamaEngine

class CommandRouter(private val llamaEngine: LlamaEngine) {

    enum class IntentType {
        MED_REMINDER,
        FOLLOW_ME,
        STOP_FOLLOW,
        COME_HERE,
        THROW_TRASH,
        WHAT_IS_THIS,
        CHECK_POSTURE,
        GENERAL_CHAT
    }

    companion object {
        private val MED_KEYWORDS = listOf(
            "medicine", "pill", "tablet", "capsule", "dose", "medication", "remind me", "reminder"
        )
        private val FOLLOW_KEYWORDS = listOf(
            "follow me", "come with me", "walk with me", "stay behind me", "track me"
        )
        private val STOP_KEYWORDS = listOf(
            "stop following", "stop", "stay here", "halt", "freeze", "wait here"
        )
        private val COME_KEYWORDS = listOf(
            "come here", "come to me", "over here", "approach me"
        )
        private val TRASH_KEYWORDS = listOf(
            "throw trash", "trash", "garbage", "bin", "waste", "throw this", "dustbin"
        )
        private val VISION_KEYWORDS = listOf(
            "what is this", "tell me about this", "identify this", "what am i holding", "look at this"
        )
        private val POSTURE_KEYWORDS = listOf(
            "check my posture", "posture", "am i sitting", "how is my back", "slouching"
        )
    }

    suspend fun classify(utterance: String): IntentType {
        val lower = utterance.lowercase().trim()

        // Fast deterministic keyword matching (~50 patterns)
        if (STOP_KEYWORDS.any { lower.contains(it) }) return IntentType.STOP_FOLLOW
        if (FOLLOW_KEYWORDS.any { lower.contains(it) }) return IntentType.FOLLOW_ME
        if (TRASH_KEYWORDS.any { lower.contains(it) }) return IntentType.THROW_TRASH
        if (COME_KEYWORDS.any { lower.contains(it) }) return IntentType.COME_HERE
        if (VISION_KEYWORDS.any { lower.contains(it) }) return IntentType.WHAT_IS_THIS
        if (POSTURE_KEYWORDS.any { lower.contains(it) }) return IntentType.CHECK_POSTURE
        if (MED_KEYWORDS.any { lower.contains(it) }) return IntentType.MED_REMINDER

        // Use Qwen3-0.6B for ambiguous utterances
        if (llamaEngine.isLoaded) {
            return when (llamaEngine.classifyIntent(utterance)) {
                "MED_REMINDER" -> IntentType.MED_REMINDER
                "FOLLOW_ME" -> IntentType.FOLLOW_ME
                "STOP_FOLLOW" -> IntentType.STOP_FOLLOW
                "COME_HERE" -> IntentType.COME_HERE
                "THROW_TRASH" -> IntentType.THROW_TRASH
                "WHAT_IS_THIS" -> IntentType.WHAT_IS_THIS
                "CHECK_POSTURE" -> IntentType.CHECK_POSTURE
                else -> IntentType.GENERAL_CHAT
            }
        }
        return IntentType.GENERAL_CHAT
    }

    fun isWakeWordPresent(text: String): Boolean {
        val normalized = text.lowercase().replace(Regex("[^a-z ]"), " ").replace(Regex("\\s+"), " ").trim()
        return normalized.contains("hey robo medic") ||
            normalized.contains("hey robomedic") ||
            normalized.contains("a robo medic") ||
            normalized.contains("hey robot medic")
    }

    fun stripWakeWord(text: String): String {
        return text
            .replace(Regex("hey\\s+robo\\s*medic", RegexOption.IGNORE_CASE), "")
            .replace(Regex("hey\\s+robot\\s*medic", RegexOption.IGNORE_CASE), "")
            .trim()
    }
}
