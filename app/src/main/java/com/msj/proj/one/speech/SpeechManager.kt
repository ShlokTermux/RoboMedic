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
import com.msj.proj.one.storage.StorageManager
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.util.Locale
import java.util.concurrent.Executors

class SpeechManager(
    private val context: Context,
    private val onSttResult: (String) -> Unit,
    private val onTtsSpoken: (String) -> Unit,
    private val onLog: (String) -> Unit
) : TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    private var voskModel: Model? = null
    private var audioRecord: AudioRecord? = null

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
        executor.execute { runVoskLoop() }
    }

    fun stopLoop() {
        isRunning = false
        isListeningActive = false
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

    @SuppressLint("MissingPermission")
    private fun runVoskLoop() {
        val modelDir = StorageManager(context).getVoskModelDir()
        if (!modelDir.exists() || modelDir.listFiles().isNullOrEmpty()) {
            onLog("Vosk model missing in Documents/RoboMedic/6_vosk_en_in")
            isRunning = false
            return
        }

        var recognizer: Recognizer? = null
        try {
            if (voskModel == null) {
                onLog("Loading Vosk en-IN model...")
                voskModel = Model(modelDir.absolutePath)
                onLog("Vosk en-IN loaded")
            }
            recognizer = Recognizer(voskModel, 16000.0f)

            val minBuf = AudioRecord.getMinBufferSize(
                16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)

            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                16000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                onLog("Mic init failed for Vosk")
                isRunning = false
                return
            }

            audioRecord = recorder
            recorder.startRecording()
            isListeningActive = true

            val buffer = ShortArray(2048)
            while (isRunning) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read <= 0 || isSpeaking) continue

                if (recognizer.acceptWaveForm(buffer, read)) {
                    val text = JSONObject(recognizer.result).optString("text", "").trim()
                    if (text.isNotEmpty()) {
                        mainHandler.post { onSttResult(text) }
                    }
                }
            }
        } catch (e: Exception) {
            onLog("Vosk STT error: ${e.message}")
        } finally {
            isListeningActive = false
            try { recognizer?.close() } catch (_: Exception) {}
            try { audioRecord?.stop(); audioRecord?.release() } catch (_: Exception) {}
            audioRecord = null
        }
    }

    fun release() {
        stopLoop()
        try { voskModel?.close() } catch (_: Exception) {}
        voskModel = null
        executor.shutdownNow()
        tts?.shutdown()
        tts = null
    }
}
