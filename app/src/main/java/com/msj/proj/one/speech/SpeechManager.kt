package com.msj.proj.one.speech

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

class SpeechManager(
    private val context: Context,
    private val onSttResult: (String) -> Unit,
    private val onTtsSpoken: (String) -> Unit,
    private val onLog: (String) -> Unit
) : TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var isSpeaking: Boolean = false
        private set

    @Volatile
    var isListeningActive: Boolean = false
        private set

    private var ttsReady = false

    fun initialize() {
        tts = TextToSpeech(context, this)
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                isSpeaking = true
                mainHandler.post { stopListeningInternal() }
            }

            override fun onDone(utteranceId: String?) {
                isSpeaking = false
                if (isRunning) {
                    mainHandler.postDelayed({ startListeningInternal() }, 350L)
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                isSpeaking = false
                if (isRunning) {
                    mainHandler.postDelayed({ startListeningInternal() }, 350L)
                }
            }
        })
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.US
            tts?.setSpeechRate(1.05f)
            ttsReady = true
            onLog("TTS initialized (en-US)")
        } else {
            onLog("TTS init failed: $status")
        }
    }

    fun startLoop() {
        isRunning = true
        mainHandler.post { startListeningInternal() }
    }

    fun stopLoop() {
        isRunning = false
        mainHandler.post {
            stopListeningInternal()
            tts?.stop()
        }
        unmuteBeepStreams()
    }

    fun speak(text: String) {
        if (text.isBlank()) return
        onTtsSpoken(text)
        if (!ttsReady) return
        isSpeaking = true
        mainHandler.post {
            stopListeningInternal()
            val params = Bundle().apply {
                putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "rm_${System.currentTimeMillis()}")
            }
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, "rm_utt")
        }
    }

    private fun startListeningInternal() {
        if (!isRunning || isSpeaking) return
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            onLog("SpeechRecognizer unavailable on device")
            return
        }
        try {
            recognizer?.destroy()
            recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        isListeningActive = true
                    }

                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        isListeningActive = false
                    }

                    override fun onError(error: Int) {
                        isListeningActive = false
                        if (isRunning && !isSpeaking) {
                            mainHandler.postDelayed({ startListeningInternal() }, 400L)
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        isListeningActive = false
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = matches?.firstOrNull()?.trim().orEmpty()
                        if (text.isNotEmpty()) {
                            onSttResult(text)
                        }
                        if (isRunning && !isSpeaking) {
                            mainHandler.postDelayed({ startListeningInternal() }, 300L)
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }

            muteBeepStreams()
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.US.toString())
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            onLog("STT start error: ${e.message}")
        }
    }

    private fun stopListeningInternal() {
        isListeningActive = false
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        recognizer = null
        unmuteBeepStreams()
    }

    private fun muteBeepStreams() {
        try {
            audioManager.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_MUTE, 0)
        } catch (_: Exception) {
        }
    }

    private fun unmuteBeepStreams() {
        try {
            audioManager.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_UNMUTE, 0)
        } catch (_: Exception) {
        }
    }

    fun release() {
        stopLoop()
        tts?.shutdown()
        tts = null
    }
}
