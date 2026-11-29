package com.msj.proj.one.logic

import java.util.Calendar
import java.util.concurrent.CopyOnWriteArrayList
import java.util.regex.Pattern

class MedicationManager {

    data class MedicationReminder(
        val id: Long,
        val medicineName: String,
        val note: String,
        val intervalMs: Long,
        var nextTriggerAtMs: Long,
        val isRecurring: Boolean
    )

    private val reminders = CopyOnWriteArrayList<MedicationReminder>()

    fun parseAndSchedule(utterance: String): MedicationReminder? {
        val lower = utterance.lowercase()
        val now = System.currentTimeMillis()

        // Extract note (e.g. "after lunch", "before dinner", "with water")
        val noteRegex = Pattern.compile("(after|before|with)\\s+(breakfast|lunch|dinner|food|meal|water)")
        val noteMatcher = noteRegex.matcher(lower)
        val note = if (noteMatcher.find()) noteMatcher.group(0) ?: "" else ""

        // Extract medicine name heuristically
        val medName = extractMedicineName(lower)

        // 1. Check relative time ("in 30 seconds", "every 10 minutes", "in 2 hours")
        val relRegex = Pattern.compile("(?:in|every)\\s+(\\d+)\\s+(second|seconds|sec|minute|minutes|min|hour|hours|hr)")
        val relMatcher = relRegex.matcher(lower)
        if (relMatcher.find()) {
            val amount = relMatcher.group(1)?.toLongOrNull() ?: 1L
            val unit = relMatcher.group(2) ?: "minutes"
            val mult = when {
                unit.startsWith("sec") -> 1_000L
                unit.startsWith("min") -> 60_000L
                else -> 3_600_000L
            }
            val interval = amount * mult
            val recurring = lower.contains("every")
            val item = MedicationReminder(
                id = now,
                medicineName = medName,
                note = note,
                intervalMs = interval,
                nextTriggerAtMs = now + interval,
                isRecurring = recurring
            )
            reminders.add(item)
            return item
        }

        // 2. Check clock time ("at 8:30 pm", "at 14:00", "at 9 am")
        val timeRegex = Pattern.compile("at\\s+(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?")
        val timeMatcher = timeRegex.matcher(lower)
        if (timeMatcher.find()) {
            var hour = timeMatcher.group(1)?.toIntOrNull() ?: 9
            val minute = timeMatcher.group(2)?.toIntOrNull() ?: 0
            val ampm = timeMatcher.group(3)
            if (ampm == "pm" && hour < 12) hour += 12
            if (ampm == "am" && hour == 12) hour = 0

            val cal = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
                set(Calendar.MINUTE, minute.coerceIn(0, 59))
                set(Calendar.SECOND, 0)
            }
            if (cal.timeInMillis <= now) {
                cal.add(Calendar.DAY_OF_YEAR, 1)
            }
            val item = MedicationReminder(
                id = now,
                medicineName = medName,
                note = note,
                intervalMs = 24 * 3_600_000L,
                nextTriggerAtMs = cal.timeInMillis,
                isRecurring = true
            )
            reminders.add(item)
            return item
        }

        // Default fallback: 1 minute reminder
        val fallback = MedicationReminder(
            id = now,
            medicineName = medName,
            note = note,
            intervalMs = 60_000L,
            nextTriggerAtMs = now + 60_000L,
            isRecurring = false
        )
        reminders.add(fallback)
        return fallback
    }

    fun checkDueReminders(nowMs: Long = System.currentTimeMillis()): List<MedicationReminder> {
        val due = mutableListOf<MedicationReminder>()
        for (rem in reminders) {
            if (nowMs >= rem.nextTriggerAtMs) {
                due.add(rem)
                if (rem.isRecurring) {
                    rem.nextTriggerAtMs = nowMs + rem.intervalMs
                } else {
                    reminders.remove(rem)
                }
            }
        }
        return due
    }

    fun clearAll() {
        reminders.clear()
    }

    private fun extractMedicineName(lower: String): String {
        val takeRegex = Pattern.compile("(?:take|remind me to take|medicine|pill|tablet)\\s+([a-z0-9-]+)")
        val m = takeRegex.matcher(lower)
        if (m.find()) {
            val candidate = m.group(1) ?: "medicine"
            if (candidate !in setOf("my", "the", "a", "in", "at", "every", "for")) {
                return candidate
            }
        }
        return "your medicine"
    }
}
