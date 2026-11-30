package com.msj.proj.one.ai

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class GeminiClient(private val context: Context) {

    data class ApiResult(
        val success: Boolean,
        val text: String,
        val activeKeyLabel: String
    )

    companion object {
        private const val PREFS_NAME = "robomedic_secure_prefs"
        private const val KEY_MAIN = "api_key_main"
        private const val KEY_FB1 = "api_key_fb1"
        private const val KEY_FB2 = "api_key_fb2"
        private const val ENDPOINT =
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent"
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val prefs by lazy {
        try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    fun saveKeys(main: String, fb1: String, fb2: String) {
        prefs.edit()
            .putString(KEY_MAIN, main.trim())
            .putString(KEY_FB1, fb1.trim())
            .putString(KEY_FB2, fb2.trim())
            .apply()
    }

    fun getKeys(): Triple<String, String, String> {
        return Triple(
            prefs.getString(KEY_MAIN, "") ?: "",
            prefs.getString(KEY_FB1, "") ?: "",
            prefs.getString(KEY_FB2, "") ?: ""
        )
    }

    fun isNetworkAvailable(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    fun getInitialStatusLabel(): String {
        if (!isNetworkAvailable()) return "Offline"
        val (main, fb1, fb2) = getKeys()
        return when {
            main.isNotBlank() -> "Main"
            fb1.isNotBlank() -> "FB1"
            fb2.isNotBlank() -> "FB2"
            else -> "Offline"
        }
    }

    suspend fun askText(prompt: String, maxWords: Int = 20): ApiResult = withContext(Dispatchers.IO) {
        val fullPrompt = "Answer in a funny, friendly way in under $maxWords words: $prompt"
        executeWithFailover(fullPrompt, null, maxWords)
    }

    suspend fun askWithImage(prompt: String, jpegBytes: ByteArray, maxWords: Int = 25): ApiResult =
        withContext(Dispatchers.IO) {
            executeWithFailover(prompt, jpegBytes, maxWords)
        }

    private fun executeWithFailover(prompt: String, jpegBytes: ByteArray?, maxWords: Int): ApiResult {
        if (!isNetworkAvailable()) {
            return ApiResult(false, "", "Offline")
        }

        val (main, fb1, fb2) = getKeys()
        val candidates = listOf(
            "Main" to main,
            "FB1" to fb1,
            "FB2" to fb2
        ).filter { it.second.isNotBlank() }

        if (candidates.isEmpty()) {
            return ApiResult(false, "", "Offline")
        }

        for ((label, apiKey) in candidates) {
            try {
                val parts = JSONArray()
                parts.put(JSONObject().put("text", prompt))
                if (jpegBytes != null) {
                    val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
                    parts.put(
                        JSONObject().put(
                            "inlineData",
                            JSONObject()
                                .put("mimeType", "image/jpeg")
                                .put("data", b64)
                        )
                    )
                }

                val bodyJson = JSONObject().put(
                    "contents",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", parts)
                    )
                )

                val request = Request.Builder()
                    .url("$ENDPOINT?key=$apiKey").addHeader("x-goog-api-key", apiKey)
                    .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                client.newCall(request).execute().use { resp ->
                    val code = resp.code
                    if (code in 200..299) {
                        val respStr = resp.body?.string().orEmpty()
                        val parsed = extractTextFromGeminiJson(respStr)
                        if (parsed.isNotBlank()) {
                            return ApiResult(true, capWords(parsed, maxWords), label)
                        }
                    } else if (code == 401 || code == 403 || code == 429 || code >= 500) {
                        // Failover to next key
                    }
                }
            } catch (_: Exception) {
                // Failover to next key
            }
        }

        return ApiResult(false, "", "Offline")
    }

    private fun extractTextFromGeminiJson(jsonStr: String): String {
        return try {
            val root = JSONObject(jsonStr)
            val candidates = root.optJSONArray("candidates") ?: return ""
            if (candidates.length() == 0) return ""
            val content = candidates.getJSONObject(0).optJSONObject("content") ?: return ""
            val parts = content.optJSONArray("parts") ?: return ""
            if (parts.length() == 0) return ""
            parts.getJSONObject(0).optString("text", "").trim()
        } catch (_: Exception) {
            ""
        }
    }

    private fun capWords(text: String, maxWords: Int): String {
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        return if (words.size > maxWords) words.take(maxWords).joinToString(" ") else words.joinToString(" ")
    }
}
