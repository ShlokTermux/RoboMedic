package com.msj.proj.one.speech

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import com.msj.proj.one.storage.StorageManager
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SpeechManager(
    private val context: Context,
    private val onSttResult: (String) -> Unit,
    private val onTtsSpoken: (String) -> Unit,
    private val onLog: (String) -> Unit
) : TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    private val wsClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var wsReady = false
    @Volatile private var audioRecord: AudioRecord? = null

    @Volatile var isRunning: Boolean = false
        private set
    @Volatile var isSpeaking: Boolean = false
        private set
    @Volatile var isListeningActive: Boolean = false
        private set

    private var ttsReady = false

    fun initialize() {
        tts = TextToSpeech(context, this)
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) { isSpeaking = true }
            override fun onDone(utteranceId: String?) {
                mainHandler.postDelayed({ isSpeaking = false }, 250L)
            }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { isSpeaking = false }
        })
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val res = tts?.setLanguage(Locale("en", "IN"))
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.language = Locale.US
            }
            tts?.setSpeechRate(1.05f)
            ttsReady = true
            onLog("TTS initialized")
        } else {
            onLog("TTS init failed: $status")
        }
    }

    fun startLoop() {
        if (isRunning) return
        isRunning = true
        executor.execute { runLiveTranscribeLoop() }
    }

    fun stopLoop() {
        isRunning = false
        isListeningActive = false
        wsReady = false
        try { webSocket?.close(1000, "Stopped") } catch (_: Exception) {}
        webSocket = null
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null
        mainHandler.post { tts?.stop() }
    }

    fun speak(text: String) {
        if (text.isBlank()) return
        onTtsSpoken(text)
        if (!ttsReady) return
        isSpeaking = true
        mainHandler.post {
            val params = Bundle().apply {
                putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "rm_${System.currentTimeMillis()}")
            }
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, "rm_utt")
        }
    }

    private fun openLiveSocket(apiKey: String) {
        wsReady = false
        try { webSocket?.close(1000, "Reconnect") } catch (_: Exception) {}

        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val req = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .build()

        webSocket = wsClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                val vocab = JSONArray(listOf(
                    "hey robo medic", "robo medic", "follow me", "come here",
                    "stop", "check my posture", "throw trash", "what is this",
                    "remind me", "medicine"
                ))
                val setup = JSONObject().put("setup", JSONObject()
                    .put("model", "models/gemini-3.5-transcribe-live")
                    .put("generationConfig", JSONObject()
                        .put("responseModalities", JSONArray().put("TEXT"))
                    )
                    .put("inputAudioTranscription", JSONObject()
                        .put("languageCodes", JSONArray().put("en-IN"))
                        .put("customVocabulary", vocab)
                    )
                )
                ws.send(setup.toString())
                wsReady = true
                onLog("Gemini 3.5 Transcribe Live connected (en-IN)")
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleServerMessage(text)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                handleServerMessage(bytes.utf8())
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                wsReady = false
                onLog("Live STT error: ${t.message ?: response?.message ?: "unknown"}")
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                wsReady = false
            }
        })
    }

    private fun handleServerMessage(raw: String) {
        try {
            val root = JSONObject(raw)
            val sc = root.optJSONObject("serverContent") ?: return
            val finalTx = sc.optJSONObject("inputTranscription")?.optString("text", "")?.trim().orEmpty()
            if (finalTx.isNotEmpty()) {
                mainHandler.post { onSttResult(finalTx) }
            }
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun runLiveTranscribeLoop() {
        val apiKey = StorageManager(context).getSttApiKey()
        if (apiKey.isBlank()) {
            onLog("Missing key in Documents/RoboMedic/gemini_stt_key.txt")
            isRunning = false
            return
        }

        try {
            val minBuf = AudioRecord.getMinBufferSize(
                16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3200)

            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                16000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                onLog("Mic init failed")
                isRunning = false
                return
            }

            audioRecord = recorder
            recorder.startRecording()
            isListeningActive = true

            // 100ms frames at 16kHz mono (1600 samples = 3200 bytes)
            val samples = ShortArray(1600)
            val pcmBytes = ByteArray(3200)
            var sessionStartMs = 0L

            while (isRunning) {
                val now = System.currentTimeMillis()
                // Live API sessions cap at 10 min; refresh cleanly at 9 min
                if (!wsReady || (now - sessionStartMs > 540_000L)) {
                    openLiveSocket(apiKey)
                    sessionStartMs = now
                    Thread.sleep(400)
                    continue
                }

                val read = recorder.read(samples, 0, samples.size)
                if (read <= 0 || isSpeaking || !wsReady) continue

                for (i in 0 until read) {
                    val v = samples[i].toInt()
                    pcmBytes[i * 2] = (v and 0xFF).toByte()
                    pcmBytes[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
                }
                val b64 = Base64.encodeToString(pcmBytes, 0, read * 2, Base64.NO_WRAP)
                val payload = JSONObject().put("realtimeInput", JSONObject()
                    .put("audio", JSONObject()
                        .put("data", b64)
                        .put("mimeType", "audio/pcm;rate=16000")
                    )
                )
                webSocket?.send(payload.toString())
            }
        } catch (e: Exception) {
            onLog("Live STT loop error: ${e.message}")
        } finally {
            isListeningActive = false
            wsReady = false
            try { webSocket?.close(1000, "Done") } catch (_: Exception) {}
            try { audioRecord?.stop(); audioRecord?.release() } catch (_: Exception) {}
            audioRecord = null
        }
    }

    fun release() {
        stopLoop()
        executor.shutdownNow()
        tts?.shutdown()
        tts = null
    }
}
