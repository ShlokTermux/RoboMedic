package com.msj.proj.one

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.util.Size
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.lifecycle.lifecycleScope
import com.msj.proj.one.ai.GeminiClient
import com.msj.proj.one.ai.LlamaEngine
import com.msj.proj.one.databinding.ActivityMainBinding
import com.msj.proj.one.hardware.SystemMonitor
import com.msj.proj.one.hardware.UsbSerialController
import com.msj.proj.one.logic.CommandRouter
import com.msj.proj.one.logic.MedicationManager
import com.msj.proj.one.speech.SpeechManager
import com.msj.proj.one.storage.StorageManager
import com.msj.proj.one.vision.PersonDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var storageManager: StorageManager
    private lateinit var geminiClient: GeminiClient
    private lateinit var llamaEngine: LlamaEngine
    private lateinit var personDetector: PersonDetector
    private lateinit var usbSerial: UsbSerialController
    private lateinit var systemMonitor: SystemMonitor
    private lateinit var medicationManager: MedicationManager
    private lateinit var commandRouter: CommandRouter
    private lateinit var speechManager: SpeechManager

    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null

    @Volatile
    private var isAiRunning = false
    @Volatile
    private var isWakeWordActivated = false
    @Volatile
    private var isFollowMode = false
    @Volatile
    private var isApproachMode = false
    @Volatile
    private var isApiBusy = false
    @Volatile
    private var isQwenBusy = false

    @Volatile
    private var latestFrameBitmap: Bitmap? = null
    private var lastFrameProcessMs = 0L
    private var lastMoveCmdMs = 0L
    private var lastActivityMs = 0L
    private var lastPostureCheckMs = 0L
    private var lastPersonScanMs = 0L

    private var monitorJob: Job? = null
    private var loopJob: Job? = null

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val denied = grants.filterValues { !it }.keys
        if (denied.isNotEmpty()) {
            logSystem("Permissions denied: $denied")
        } else {
            logSystem("All runtime permissions granted")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        initCoreComponents()
        setupSidebarAndUi()
        requestRequiredPermissions()
        startResourceMonitor()
    }

    private fun initCoreComponents() {
        storageManager = StorageManager(this)
        val baseDir = storageManager.ensureFolderStructure()
        logSystem("Storage ready: ${baseDir.absolutePath}")

        geminiClient = GeminiClient(this)
        llamaEngine = LlamaEngine()
        personDetector = PersonDetector()
        systemMonitor = SystemMonitor(this)
        medicationManager = MedicationManager()
        commandRouter = CommandRouter(llamaEngine)

        usbSerial = UsbSerialController(
            context = this,
            onLineReceived = { line -> handleSerialRx(line) },
            onTxLogged = { tx -> logSerial(tx) },
            onConnectionChanged = { connected, msg ->
                runOnUiThread {
                    binding.btnArduinoConnect.text = if (connected) "USB: ON" else "USB: OFF"
                    logSystem(msg)
                }
            }
        )
        usbSerial.register()

        speechManager = SpeechManager(
            context = this,
            onSttResult = { text -> handleSttInput(text) },
            onTtsSpoken = { text -> logTranscript("TTS", text) },
            onLog = { msg -> logSystem(msg) }
        )
        speechManager.initialize()
    }

    private fun setupSidebarAndUi() {
        // Set sidebar width to 50% of screen width
        val screenWidth = resources.displayMetrics.widthPixels
        binding.sidebarMenu.layoutParams = binding.sidebarMenu.layoutParams.apply {
            width = screenWidth / 2
        }

        // Load saved API keys
        val (main, fb1, fb2) = geminiClient.getKeys()
        binding.etApiKeyMain.setText(main)
        binding.etApiKeyFb1.setText(fb1)
        binding.etApiKeyFb2.setText(fb2)
        updateApiStatusLabel(geminiClient.getInitialStatusLabel())

        // Load Arduino code & Circuit Connections into Sidebar
        val arduinoCode = storageManager.readBundledArduinoCode()
        binding.tvArduinoCode.text = arduinoCode
        binding.tvCircuitConnections.text = buildCircuitConnectionsText()

        binding.btnMenu.setOnClickListener {
            if (binding.drawerLayout.isDrawerOpen(GravityCompat.START)) {
                binding.drawerLayout.closeDrawer(GravityCompat.START)
            } else {
                binding.drawerLayout.openDrawer(GravityCompat.START)
            }
        }

        binding.btnSaveApiKeys.setOnClickListener {
            geminiClient.saveKeys(
                binding.etApiKeyMain.text.toString(),
                binding.etApiKeyFb1.text.toString(),
                binding.etApiKeyFb2.text.toString()
            )
            updateApiStatusLabel(geminiClient.getInitialStatusLabel())
            Toast.makeText(this, "API Keys Saved", Toast.LENGTH_SHORT).show()
            logSystem("Gemini API keys updated")
        }

        binding.btnCopyArduinoCode.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("robo_medic.ino", arduinoCode))
            Toast.makeText(this, "Arduino code copied", Toast.LENGTH_SHORT).show()
        }

        binding.btnExportArduinoCode.setOnClickListener {
            val dest = storageManager.getArduinoExportFile()
            val ok = storageManager.copyBundledArduinoAsset(dest)
            Toast.makeText(
                this,
                if (ok) "Exported to ${dest.absolutePath}" else "Export failed",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnArduinoConnect.setOnClickListener {
            if (usbSerial.isConnected) {
                usbSerial.disconnect()
            } else {
                usbSerial.connect()
            }
        }

        binding.btnToggleAi.setOnClickListener {
            if (isAiRunning) {
                stopAiSystem()
            } else {
                startAiSystem()
            }
        }
    }

    private fun startAiSystem() {
        isAiRunning = true
        binding.btnToggleAi.text = "STOP AI"
        logSystem("Starting RoboMedic AI System...")
        updateApiStatusLabel(geminiClient.getInitialStatusLabel())

        lifecycleScope.launch {
            // 1. Load Qwen3-0.6B-Q4_K_M.gguf
            val qwenFile = storageManager.getQwenModelFile()
            if (qwenFile.exists()) {
                logSystem("Loading Qwen3: ${qwenFile.name}")
                val ok = llamaEngine.load(qwenFile.absolutePath)
                logSystem(if (ok) "Qwen3 loaded (non-thinking mode)" else "Qwen3 load FAILED")
            } else {
                logSystem("Missing GGUF: ${qwenFile.absolutePath}")
            }

            // 2. Load EfficientDet-Lite2 INT8
            val detFile = storageManager.getEfficientDetModelFile()
            if (detFile.exists()) {
                val ok = withContext(Dispatchers.IO) { personDetector.load(detFile) }
                logSystem(if (ok) "EfficientDet-Lite2 loaded" else "EfficientDet load FAILED")
            } else {
                logSystem("Missing TFLite: ${detFile.absolutePath}")
            }

            // 3. Start Front Camera (720p, 5fps)
            startFrontCamera()

            // 4. Start STT & TTS loop
            speechManager.startLoop()
            logSystem("Say \"Hey Robo Medic\" to activate")

            // 5. Start Deterministic Control Loop (Medications, Idle Posture, Person Scan)
            startControlLoop()
        }
    }

    private fun stopAiSystem() {
        isAiRunning = false
        isWakeWordActivated = false
        isFollowMode = false
        isApproachMode = false
        binding.btnToggleAi.text = "START AI"

        loopJob?.cancel()
        speechManager.stopLoop()
        stopCamera()
        personDetector.unload()
        llamaEngine.unload()
        usbSerial.sendCommand('x')

        runOnUiThread {
            binding.tvCameraOverlay.text = "CAM: OFF"
            binding.tvGpuMonitor.text = "IDLE\n--ms"
        }
        logSystem("RoboMedic AI System stopped")
    }

    private fun startFrontCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider
                provider.unbindAll()

                val preview = Preview.Builder()
                    .setTargetResolution(Size(1280, 720))
                    .build()
                    .also { it.setSurfaceProvider(binding.previewView.surfaceProvider) }

                val analysis = ImageAnalysis.Builder()
                    .setTargetResolution(Size(1280, 720))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                analysis.setAnalyzer(cameraExecutor) { imageProxy ->
                    processCameraFrame(imageProxy)
                }

                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_FRONT_CAMERA,
                    preview,
                    analysis
                )
                runOnUiThread { binding.tvCameraOverlay.text = "CAM: 720p 5FPS" }
            } catch (e: Exception) {
                logSystem("Camera error: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopCamera() {
        try {
            cameraProvider?.unbindAll()
        } catch (_: Exception) {
        }
    }

    private fun processCameraFrame(imageProxy: ImageProxy) {
        val now = System.currentTimeMillis()
        // Cap in-memory stream to 5 fps (200ms)
        if (now - lastFrameProcessMs < 200L) {
            imageProxy.close()
            return
        }
        lastFrameProcessMs = now

        val bitmap = imageProxyToBitmap(imageProxy)
        imageProxy.close()
        if (bitmap == null || !isAiRunning) return

        latestFrameBitmap = bitmap

        if (!isWakeWordActivated) return

        // Run EfficientDet-Lite2 when following, approaching, or checking idle presence
        if (isFollowMode || isApproachMode || (now - lastActivityMs > 55_000L)) {
            val res = personDetector.detectPerson(bitmap)
            runOnUiThread {
                binding.tvGpuMonitor.text = "${res.delegateName}\n${res.latencyMs}ms"
            }

            if (isFollowMode) {
                handlePersonTracking(res.bestPerson, stopAtTarget = false)
            } else if (isApproachMode) {
                handlePersonTracking(res.bestPerson, stopAtTarget = true)
            }
        }
    }

    private fun handlePersonTracking(person: PersonDetector.Detection?, stopAtTarget: Boolean) {
        val now = System.currentTimeMillis()
        if (now - lastMoveCmdMs < 350L) return

        if (person == null) {
            if (isApproachMode && now - lastPersonScanMs > 30_000L) {
                lastPersonScanMs = now
                // Rotate to scan room
                usbSerial.sendCommand('d')
                lastMoveCmdMs = now
            }
            return
        }

        // Steering: keep person centered (0.35 .. 0.65)
        when {
            person.centerXNorm < 0.35f -> {
                usbSerial.sendCommand('a')
                lastMoveCmdMs = now
                return
            }
            person.centerXNorm > 0.65f -> {
                usbSerial.sendCommand('d')
                lastMoveCmdMs = now
                return
            }
        }

        // Distance estimation (~75cm corresponds to bounding box height ~0.52..0.68 on 720p)
        when {
            person.heightNorm < 0.50f -> {
                usbSerial.sendCommand('w')
                lastMoveCmdMs = now
            }
            person.heightNorm > 0.72f -> {
                usbSerial.sendCommand('s')
                lastMoveCmdMs = now
            }
            else -> {
                if (stopAtTarget) {
                    isApproachMode = false
                    usbSerial.sendCommand('x')
                    speechManager.speak("I am here.")
                }
            }
        }
    }

    private fun startControlLoop() {
        loopJob?.cancel()
        loopJob = lifecycleScope.launch {
            while (isActive && isAiRunning) {
                delay(1_000L)
                if (!isWakeWordActivated) continue

                val now = System.currentTimeMillis()

                // 1. Check Medication Reminders
                val dueMeds = medicationManager.checkDueReminders(now)
                for (med in dueMeds) {
                    val noteSuffix = if (med.note.isNotBlank()) " ${med.note}" else ""
                    val msg = "Medication reminder: please take ${med.medicineName}$noteSuffix."
                    logSystem(msg)
                    speechManager.speak(msg)
                }

                // 2. 60-second Idle Posture Timer
                val idleFor = now - lastActivityMs
                val sincePosture = now - lastPostureCheckMs
                if (idleFor >= 60_000L && sincePosture >= 60_000L &&
                    !speechManager.isSpeaking && !isApiBusy && !isQwenBusy
                ) {
                    val frame = latestFrameBitmap
                    if (frame != null) {
                        val det = withContext(Dispatchers.Default) { personDetector.detectPerson(frame) }
                        if (det.bestPerson != null) {
                            lastPostureCheckMs = now
                            checkPostureViaGemini(frame, silentIfGood = true)
                        }
                    }
                }
            }
        }
    }

    private fun handleSttInput(rawText: String) {
        logTranscript("STT", rawText)
        lastActivityMs = System.currentTimeMillis()

        if (!isWakeWordActivated) {
            if (commandRouter.isWakeWordPresent(rawText)) {
                isWakeWordActivated = true
                lastActivityMs = System.currentTimeMillis()
                lastPostureCheckMs = System.currentTimeMillis()
                logSystem("Wake word detected! Timers & tracking armed.")
                val remainder = commandRouter.stripWakeWord(rawText)
                if (remainder.isBlank()) {
                    speechManager.speak("Yes, I am listening.")
                    return
                }
                routeCommand(remainder)
            }
            return
        }

        val cleaned = commandRouter.stripWakeWord(rawText).ifBlank { rawText }
        routeCommand(cleaned)
    }

    private fun routeCommand(utterance: String) {
        lifecycleScope.launch {
            isQwenBusy = true
            val intent = commandRouter.classify(utterance)
            isQwenBusy = false
            logSystem("Intent: $intent")

            when (intent) {
                CommandRouter.IntentType.MED_REMINDER -> {
                    val med = medicationManager.parseAndSchedule(utterance)
                    if (med != null) {
                        val noteStr = if (med.note.isNotBlank()) " (${med.note})" else ""
                        speechManager.speak("Reminder set for ${med.medicineName}$noteStr.")
                    }
                }
                CommandRouter.IntentType.FOLLOW_ME -> {
                    isApproachMode = false
                    isFollowMode = true
                    speechManager.speak("Following you now.")
                }
                CommandRouter.IntentType.STOP_FOLLOW -> {
                    isFollowMode = false
                    isApproachMode = false
                    usbSerial.sendCommand('x')
                    speechManager.speak("Stopping right here.")
                }
                CommandRouter.IntentType.COME_HERE,
                CommandRouter.IntentType.THROW_TRASH -> {
                    isFollowMode = false
                    isApproachMode = true
                    lastPersonScanMs = 0L
                    speechManager.speak("Coming to you.")
                }
                CommandRouter.IntentType.WHAT_IS_THIS -> {
                    val frame = latestFrameBitmap
                    if (frame != null) {
                        describeObjectViaGemini(frame)
                    } else {
                        speechManager.speak("My camera frame is not ready yet.")
                    }
                }
                CommandRouter.IntentType.CHECK_POSTURE -> {
                    val frame = latestFrameBitmap
                    if (frame != null) {
                        checkPostureViaGemini(frame, silentIfGood = false)
                    } else {
                        speechManager.speak("I cannot see you right now.")
                    }
                }
                CommandRouter.IntentType.GENERAL_CHAT -> {
                    answerGeneralQuestion(utterance)
                }
            }
        }
    }

    private suspend fun describeObjectViaGemini(bitmap: Bitmap) {
        isApiBusy = true
        val jpeg = withContext(Dispatchers.Default) { bitmapToJpeg(bitmap) }
        val res = geminiClient.askWithImage(
            "Identify the main object in front of the camera and describe it in a friendly way in under 25 words.",
            jpeg,
            maxWords = 25
        )
        isApiBusy = false
        updateApiStatusLabel(res.activeKeyLabel)
        if (res.success) {
            speechManager.speak(res.text)
        } else {
            speechManager.speak("I am offline and cannot inspect objects right now.")
        }
    }

    private suspend fun checkPostureViaGemini(bitmap: Bitmap, silentIfGood: Boolean) {
        isApiBusy = true
        val jpeg = withContext(Dispatchers.Default) { bitmapToJpeg(bitmap) }
        val res = geminiClient.askWithImage(
            "Check if the person in this image is sitting. If sitting with poor or slouched posture, give a short friendly posture correction in under 20 words. If posture looks good or not sitting, reply ONLY: GOOD",
            jpeg,
            maxWords = 20
        )
        isApiBusy = false
        updateApiStatusLabel(res.activeKeyLabel)
        if (res.success) {
            val txt = res.text.trim()
            if (txt.equals("GOOD", ignoreCase = true)) {
                if (!silentIfGood) {
                    speechManager.speak("Your posture looks great!")
                }
            } else {
                speechManager.speak(txt)
            }
        } else if (!silentIfGood) {
            speechManager.speak("Posture check requires an internet connection.")
        }
    }

    private suspend fun answerGeneralQuestion(utterance: String) {
        isApiBusy = true
        val apiRes = geminiClient.askText(utterance, maxWords = 20)
        isApiBusy = false
        updateApiStatusLabel(apiRes.activeKeyLabel)

        if (apiRes.success) {
            speechManager.speak(apiRes.text)
            return
        }

        // Offline fallback to local Qwen3-0.6B (capped at 15 words)
        if (llamaEngine.isLoaded) {
            isQwenBusy = true
            val localAns = llamaEngine.generate(utterance, maxWords = 15)
            isQwenBusy = false
            if (localAns.isNotBlank()) {
                speechManager.speak(localAns)
                return
            }
        }
        speechManager.speak("Sorry, my local brain is still loading.")
    }

    private fun handleSerialRx(line: String) {
        logSerial("RX: $line")
        when (line.trim()) {
            "w_obs" -> {
                usbSerial.sendCommand('s')
                if (isAiRunning) speechManager.speak("Obstacle detected")
            }
            "s_obs" -> {
                usbSerial.sendCommand('w')
                if (isAiRunning) speechManager.speak("Obstacle detected")
            }
            "a_obs" -> {
                usbSerial.sendCommand('d')
                if (isAiRunning) speechManager.speak("Obstacle detected")
            }
            "d_obs" -> {
                usbSerial.sendCommand('a')
                if (isAiRunning) speechManager.speak("Obstacle detected")
            }
        }
    }

    private fun startResourceMonitor() {
        monitorJob = lifecycleScope.launch {
            while (isActive) {
                val snap = withContext(Dispatchers.Default) { systemMonitor.sample() }
                binding.tvRamMonitor.text = snap.ramText
                binding.tvCpuMonitor.text = snap.cpuText
                delay(1_000L)
            }
        }
    }

    private fun updateApiStatusLabel(label: String) {
        runOnUiThread {
            binding.tvApiStatus.text = label
        }
    }

    private fun logSerial(msg: String) {
        runOnUiThread {
            val line = "[${timeFmt.format(Date())}] $msg\n"
            binding.tvSerialMonitor.append(line)
            binding.scrollSerial.post { binding.scrollSerial.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun logSystem(msg: String) {
        runOnUiThread {
            val line = "[${timeFmt.format(Date())}] $msg\n"
            binding.tvSystemLog.append(line)
            binding.scrollSystemLog.post { binding.scrollSystemLog.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun logTranscript(role: String, msg: String) {
        runOnUiThread {
            val line = "[${timeFmt.format(Date())}] $role: $msg\n"
            binding.tvTranscript.append(line)
            binding.scrollTranscript.post { binding.scrollTranscript.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun imageProxyToBitmap(image: ImageProxy): Bitmap? {
        return try {
            val yBuffer = image.planes[0].buffer
            val uBuffer = image.planes[1].buffer
            val vBuffer = image.planes[2].buffer

            val ySize = yBuffer.remaining()
            val uSize = uBuffer.remaining()
            val vSize = vBuffer.remaining()

            val nv21 = ByteArray(ySize + uSize + vSize)
            yBuffer.get(nv21, 0, ySize)
            vBuffer.get(nv21, ySize, vSize)
            uBuffer.get(nv21, ySize + vSize, uSize)

            val yuvImage = YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
            val out = ByteArrayOutputStream()
            yuvImage.compressToJpeg(Rect(0, 0, image.width, image.height), 75, out)
            val bytes = out.toByteArray()
            val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null

            val rotation = image.imageInfo.rotationDegrees
            if (rotation != 0) {
                val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
                Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
            } else {
                raw
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun bitmapToJpeg(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 75, out)
        return out.toByteArray()
    }

    private fun requestRequiredPermissions() {
        val perms = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_EXTERNAL_STORAGE
        )
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q) {
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
            }
        }
    }

    private fun buildCircuitConnectionsText(): String {
        return """
POWER (2S3P 18650, 7.4V-8.4V + BMS + Switch):
- Pack (+) -> +VMOT rail (L293D Pin 8 VCC2)
- Pack (-) -> Common GND rail + Arduino GND

L293D MOTOR DRIVER:
- Pin 8  (VCC2) -> +VMOT (7.4V-8.4V)
- Pin 16 (VCC1) -> Arduino 5V (NEVER 8.4V)
- Pin 1  (EN1,2)-> Arduino 5V
- Pin 9  (EN3,4)-> Arduino 5V
- Pins 4,5,12,13 (GND) -> Common GND
- IN1,IN2,IN3,IN4 -> Arduino D4,D5,D6,D7
- OUT1/OUT2 -> Left BO Motor (+/-)
- OUT3/OUT4 -> Right BO Motor (+/-)

4x HC-SR04 ULTRASONIC SENSORS:
- All VCC -> Arduino 5V | All GND -> GND
- Front: Trig A2 | Echo D8
- Right: Trig A3 | Echo D9
- Back:  Trig A4 | Echo D10
- Left:  Trig A5 | Echo D11

USB OTG SERIAL:
- Arduino UNO USB-B -> OTG -> Phone (115200)
        """.trimIndent()
    }

    override fun onDestroy() {
        super.onDestroy()
        monitorJob?.cancel()
        stopAiSystem()
        speechManager.release()
        usbSerial.unregister()
        cameraExecutor.shutdown()
    }
}
