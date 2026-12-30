package com.visionaid.app.ui.chat

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonParser
import com.visionaid.app.data.remote.Personas
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import com.visionaid.app.data.remote.AiPipeline
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import com.visionaid.app.data.remote.EngineException
import com.visionaid.app.data.remote.Laptop
import com.google.gson.Gson
import com.visionaid.app.data.remote.PipelineSettings
import com.visionaid.app.data.model.ChatMessageItem
import com.visionaid.app.data.model.ChatRequest
import com.visionaid.app.data.model.HardwareCameraRequest
import com.visionaid.app.data.model.VisionRequest
import com.visionaid.app.data.remote.HardwareIntakeEvent
import com.visionaid.app.data.remote.LocalHardwareHubService
import com.visionaid.app.data.remote.SseGhostClickService
import com.visionaid.app.data.remote.SseHardwareEvent
import com.visionaid.app.data.remote.VisionApiService
import com.visionaid.app.data.repository.DeviceHealthRepository
import com.visionaid.app.domain.router.IntentAction
import com.visionaid.app.domain.router.RouterEngine
import com.visionaid.app.util.TtsManager
import android.graphics.BitmapFactory
import android.util.Base64
import com.visionaid.app.data.face.FaceMemoryRepository
import com.visionaid.app.data.face.FaceMatchResult
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale
import kotlin.math.roundToInt
import java.util.UUID

sealed class ChatEvent {
    data class TriggerNavigation(val destination: String) : ChatEvent()
    data class TriggerPhoneCamera(val prompt: String) : ChatEvent()
}

data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val sender: String, // "user" or "ai"
    val text: String,
    val timestamp: Long = System.currentTimeMillis(),
    val imageUrl: String? = null
)

data class ChatUiState(
    val messages: List<ChatMessage> = emptyList(),
    val isRecording: Boolean = false,
    val isProcessing: Boolean = false,
    val isOpen: Boolean = false
)

class ChatViewModel(
    private val apiService: VisionApiService,
    private val sseService: SseGhostClickService,
    private val ttsManager: TtsManager,
    private val vibrator: Vibrator,
    private val routerEngine: RouterEngine,
    private val healthRepo: DeviceHealthRepository? = null,
    private val faceMemoryRepo: FaceMemoryRepository? = null
) : ViewModel() {

    private val _uiState = MutableStateFlow(ChatUiState())
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    private val _chatEvents = MutableSharedFlow<ChatEvent>()
    val chatEvents: SharedFlow<ChatEvent> = _chatEvents.asSharedFlow()

    // Buffered, so a request made while no screen is listening yet (chat still opening, or closed)
    // is still handled instead of being lost.
    private val _cameraRequests = Channel<String>(Channel.BUFFERED)
    /** Prompts that need a photo from the phone's own camera. MainScreen takes the photo. */
    val cameraRequests: Flow<String> = _cameraRequests.receiveAsFlow()

    private var speechRecognizer: SpeechRecognizer? = null
    private var lastProcessedTranscript: String = ""
    private var lastProcessedTime: Long = 0L
    private var lastAudioUploadTime: Long = 0L

    init {
        observeSseEvents()
        observeHardwareRecordingState()
        observeHardwareHubEvents()
    }

    private fun observeHardwareHubEvents() {
        viewModelScope.launch {
            LocalHardwareHubService.hardwareEvents.collect { event ->
                when (event) {
                    is HardwareIntakeEvent.MicPing -> {
                        healthRepo?.markMicOnline()
                    }
                    is HardwareIntakeEvent.CamPing -> {
                        healthRepo?.markCamOnline()
                    }
                    is HardwareIntakeEvent.SensorTelemetry -> {
                        healthRepo?.updateSensors(event.distanceCm, event.pirMotion)
                    }
                    is HardwareIntakeEvent.PcmAudioReceived -> {
                        healthRepo?.markMicOnline()
                        handleLocalHardwareAudio(event.pcmData)
                    }
                    is HardwareIntakeEvent.CameraFrameReceived -> {
                        healthRepo?.markCamOnline()
                    }
                    is HardwareIntakeEvent.SosTriggered -> {
                        closeChat()
                    }
                }
            }
        }
    }

    private fun handleLocalHardwareAudio(pcmData: ByteArray) {
        if (pcmData.size < 12000) {
            Log.d("ChatViewModel", "Ignored short hardware audio: ${pcmData.size} bytes")
            return
        }
        val now = System.currentTimeMillis()
        if (_uiState.value.isProcessing || (now - lastAudioUploadTime < 2000L)) {
            Log.d("ChatViewModel", "Ignored concurrent or rapid hardware audio upload (cooldown active)")
            return
        }
        lastAudioUploadTime = now

        _uiState.update { it.copy(isOpen = true, isRecording = false, isProcessing = true) }
        vibrator.vibrate(VibrationEffect.createOneShot(50, VibrationEffect.DEFAULT_AMPLITUDE))
        ttsManager.stop()
        viewModelScope.launch {
            try {
                val mediaType = "application/octet-stream".toMediaTypeOrNull()
                val requestBody = pcmData.toRequestBody(mediaType)
                val response = apiService.uploadAudio("application/octet-stream", requestBody)
                if (response.isSuccessful && response.body() != null) {
                    try {
                        val rawStr = response.body()!!.string()
                        val json = JsonParser.parseString(rawStr).asJsonObject
                        val text = json.get("text")?.asString ?: ""
                        val transcript = json.get("transcript")?.asString ?: ""
                        if (transcript.isNotBlank()) {
                            handleAudioResult(transcript, text)
                        } else {
                            _uiState.update { it.copy(isProcessing = false) }
                        }
                    } catch (e: Exception) {
                        Log.e("ChatViewModel", "Error parsing upload response", e)
                        _uiState.update { it.copy(isProcessing = false) }
                    }
                } else {
                    Log.e("ChatViewModel", "Hardware audio upload failed: ${response.code()}")
                    _uiState.update { it.copy(isProcessing = false) }
                }
            } catch (e: Exception) {
                Log.e("ChatViewModel", "Exception uploading hardware audio", e)
                _uiState.update { it.copy(isProcessing = false) }
            }
        }
    }

    private fun observeHardwareRecordingState() {
        viewModelScope.launch {
            sseService.isHardwareRecording.collect { recording ->
                _uiState.update { it.copy(isRecording = recording) }
            }
        }
    }

    private fun observeSseEvents() {
        viewModelScope.launch {
            sseService.events.collect { event ->
                when (event) {
                    is SseHardwareEvent.HardwareBtnTouched -> {
                        vibrator.vibrate(VibrationEffect.createOneShot(50, VibrationEffect.DEFAULT_AMPLITUDE))
                        ttsManager.stop()
                        _uiState.update { it.copy(isOpen = true, isRecording = true) }
                    }
                    is SseHardwareEvent.HardwareBtnReleased -> {
                        _uiState.update { it.copy(isRecording = false, isProcessing = true) }
                    }
                    is SseHardwareEvent.AudioResult -> {
                        handleAudioResult(event.transcript, event.text)
                    }
                }
            }
        }
    }

    private suspend fun handleAudioResult(transcript: String, pregenText: String) {
        val now = System.currentTimeMillis()
        if (transcript.equals(lastProcessedTranscript, ignoreCase = true) && (now - lastProcessedTime) < 3000L) {
            return
        }
        lastProcessedTranscript = transcript
        lastProcessedTime = now

        addMessage(ChatMessage(sender = "user", text = transcript))
        
        // The cloud voice route also writes a Groq reply. With another engine selected, only
        // its transcript is used, and the reply comes from that engine.
        val pregen = if (PipelineSettings.pipeline == AiPipeline.GROQ) pregenText else ""
        routerEngine.dispatch(transcript, pregen) { action ->
            when (action) {
                is IntentAction.GeneralChat -> {
                    if (action.pregenResponse.isNullOrBlank()) {
                        sendMessageInternal(transcript)
                    } else {
                        addMessage(ChatMessage(sender = "ai", text = action.pregenResponse))
                        ttsManager.speak(action.pregenResponse)
                        _uiState.update { it.copy(isProcessing = false) }
                    }
                }
                is IntentAction.Vision -> {
                    handleVisionInChat(action.text)
                }
                is IntentAction.Navigation -> {
                    Log.d("ChatViewModel", "Routed to Navigation: ${action.destination}")
                    _uiState.update { it.copy(isProcessing = false) }
                    _chatEvents.emit(ChatEvent.TriggerNavigation(action.destination))
                }
                is IntentAction.LocationInfo -> {
                    Log.d("ChatViewModel", "Routed to LocationInfo")
                    _uiState.update { it.copy(isProcessing = false) }
                }
                is IntentAction.PlaceSearch -> {
                    Log.d("ChatViewModel", "Routed to PlaceSearch")
                    _uiState.update { it.copy(isProcessing = false) }
                }
            }
        }
    }

    fun openChat() {
        _uiState.update { it.copy(isOpen = true) }
    }

    fun closeChat() {
        stopListening()
        _uiState.update { it.copy(isOpen = false) }
    }

    private fun say(text: String) {
        addMessage(ChatMessage(sender = "ai", text = text))
        ttsManager.speak(text)
    }

    fun addMessage(message: ChatMessage) {
        _uiState.update { it.copy(messages = it.messages + message) }
    }

    fun setProcessing(processing: Boolean) {
        _uiState.update { it.copy(isProcessing = processing) }
    }

    fun startListening(context: Context) {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            Log.e("ChatViewModel", "Speech recognition not available on device")
            return
        }
        ttsManager.stop()
        _uiState.update { it.copy(isRecording = true) }

        // Speculative Pre-warm: capture ESP32-CAM frame immediately while user is speaking
        if (LocalHardwareHubService.isCameraConnected()) {
            LocalHardwareHubService.triggerCameraCapture()
        }

        if (speechRecognizer == null) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
            speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    _uiState.update { it.copy(isRecording = false, isProcessing = true) }
                }

                override fun onError(error: Int) {
                    Log.e("ChatViewModel", "Speech recognizer error: $error")
                    _uiState.update { it.copy(isRecording = false, isProcessing = false) }
                    if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        ttsManager.speak("I didn't catch that.")
                    } else if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                        ttsManager.speak("I need microphone permission to listen.")
                    }
                }

                override fun onResults(results: Bundle?) {
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    if (!matches.isNullOrEmpty()) {
                        val text = matches[0]
                        sendMessage(text)
                    } else {
                        _uiState.update { it.copy(isProcessing = false) }
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
        }
        speechRecognizer?.startListening(intent)
    }

    fun stopListening() {
        _uiState.update { it.copy(isRecording = false) }
        try {
            speechRecognizer?.stopListening()
        } catch (e: Exception) {
            Log.e("ChatViewModel", "Error stopping speech recognizer", e)
        }
    }

    fun sendMessage(text: String) {
        if (text.isBlank()) return
        addMessage(ChatMessage(sender = "user", text = text))
        _uiState.update { it.copy(isProcessing = true) }
        
        viewModelScope.launch {
            routerEngine.dispatch(text) { action ->
                when (action) {
                    is IntentAction.Vision -> {
                        handleVisionInChat(action.text)
                    }
                    is IntentAction.Navigation -> {
                        _uiState.update { it.copy(isProcessing = false) }
                        _chatEvents.emit(ChatEvent.TriggerNavigation(action.destination))
                    }
                    else -> {
                        sendMessageInternal(text)
                    }
                }
            }
        }
    }

    fun triggerCameraDirectly() {
        viewModelScope.launch {
            handleVisionInChat("Describe what is in front of me.")
        }
    }

    private suspend fun handleVisionInChat(prompt: String) {
        _uiState.update { it.copy(isProcessing = true) }
        val isCamOnline = LocalHardwareHubService.isCameraConnected() || (healthRepo?.healthState?.value?.camOnline == true)

        // Priority 1: Local ESP32-CAM if online
        if (isCamOnline) {
            try {
                Log.d("ChatViewModel", "ESP32-CAM is online. Requesting local hardware camera frame...")
                val localFrame = LocalHardwareHubService.captureImageFromCamera(10000)

                if (!localFrame.isNullOrBlank()) {
                    Log.d("ChatViewModel", "Received ESP32-CAM frame. Analyzing with Vision AI...")
                    analyzeLocalPhoneImage(localFrame, prompt)
                    return
                } else {
                    Log.w("ChatViewModel", "Timeout or empty frame from local ESP32-CAM, retrying...")
                }
            } catch (e: Exception) {
                Log.w("ChatViewModel", "Local ESP32-CAM trigger failed, retrying...", e)
            }

            // Retry local ESP32-CAM once more before giving up
            try {
                Log.d("ChatViewModel", "Retrying ESP32-CAM capture...")
                val retryFrame = LocalHardwareHubService.captureImageFromCamera(6000)
                if (!retryFrame.isNullOrBlank()) {
                    Log.d("ChatViewModel", "Received ESP32-CAM frame on retry. Analyzing with Vision AI...")
                    analyzeLocalPhoneImage(retryFrame, prompt)
                    return
                }
            } catch (e: Exception) {
                Log.w("ChatViewModel", "Retry ESP32-CAM capture failed", e)
            }

            // Fallback to cloud trigger if available
            try {
                val response = withTimeoutOrNull(5000) {
                    apiService.triggerHardwareCamera(HardwareCameraRequest(prompt))
                }
                if (response != null && response.isSuccessful && response.body() != null && !response.body()?.description.isNullOrBlank()) {
                    val body = response.body()!!
                    val desc = body.description ?: "Captured scene image from ESP32-CAM."
                    val imageUrl = body.image?.let { img ->
                        if (img.startsWith("data:")) img else "data:image/jpeg;base64,$img"
                    }
                    val spokenDesc = sanitizeForSpeech(desc)
                    addMessage(ChatMessage(sender = "ai", text = desc, imageUrl = imageUrl))
                    ttsManager.speak(spokenDesc)
                    _uiState.update { it.copy(isProcessing = false) }
                    return
                }
            } catch (e: Exception) {
                Log.w("ChatViewModel", "Remote ESP32-CAM trigger failed", e)
            }

            // IMPORTANT: When ESP32-CAM is connected/online, NEVER silently switch to phone camera!
            Log.w("ChatViewModel", "ESP32-CAM frame capture failed after retries. Notifying user without phone camera fallback.")
            val failureMsg = "Camera frame was not received. Please point your ESP32 camera and ask again."
            addMessage(ChatMessage(sender = "ai", text = failureMsg))
            ttsManager.speak(failureMsg)
            _uiState.update { it.copy(isProcessing = false) }
            return
        }

        // Priority 2: Silent Phone Camera Frame Capture ONLY when completely disconnected from ESP32-CAM (standalone mode)
        Log.d("ChatViewModel", "No hardware camera detected. Using phone camera capture...")
        _uiState.update { it.copy(isProcessing = false) }
        _cameraRequests.send(prompt)
    }

    /**
     * Converts raw ultrasonic distance in cm to natural visual and spoken phrases.
     */
    private fun formatDistanceDescription(distanceCm: Float?): Pair<String, String>? {
        if (distanceCm == null || distanceCm <= 0f || distanceCm > 400f) return null
        val cm = distanceCm.roundToInt()
        val visual: String
        val spoken: String
        when {
            cm < 30 -> {
                visual = "about ${cm} cm away (very close)"
                spoken = "about ${cm} centimetres away, very close"
            }
            cm < 100 -> {
                visual = "about ${cm} cm away"
                spoken = "about ${cm} centimetres away"
            }
            else -> {
                val meters = String.format(Locale.US, "%.1f", cm / 100.0)
                visual = "about $meters metres away"
                spoken = "about $meters metres away"
            }
        }
        return Pair(visual, spoken)
    }

    /**
     * Strips accuracy / confidence percentages (e.g. "(85%)", "(58% match)", "82%") from spoken text
     * so that accuracy is strictly shown visually in the chat UI and NEVER read aloud by TTS.
     * Also converts "cm" to "centimetres" for natural spoken cadence.
     */
    private fun sanitizeForSpeech(text: String): String {
        return text
            .replace(Regex("""\s*\(\s*\d+%\s*(?:match|hunch|accuracy|confidence)?\s*\)""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\b\d+%\s*(?:match|hunch|accuracy|confidence)?\b""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\b(\d+)\s*cm\b""", RegexOption.IGNORE_CASE), "$1 centimetres")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
    }

    fun analyzeLocalPhoneImage(base64: String, prompt: String = "Describe what is in front of me") {
        val dataUri = if (base64.startsWith("data:")) base64 else "data:image/jpeg;base64,$base64"
        _uiState.update { it.copy(isProcessing = true) }

        viewModelScope.launch {
            val faceMatches = mutableListOf<FaceMatchResult>()
            try {
                if (faceMemoryRepo != null) {
                    val cleanBase64 = if (base64.contains(",")) base64.substringAfter(",") else base64
                    val bytes = Base64.decode(cleanBase64, Base64.DEFAULT)
                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (bitmap != null) {
                        Log.i("ChatViewModel", "Running local multi-face recognition on image (${bitmap.width}x${bitmap.height})...")
                        val matches = faceMemoryRepo.recognizeAllFacesInBitmap(bitmap)
                        for (match in matches) {
                            faceMatches.add(match)
                            Log.i("ChatViewModel", "Biometric face match found: ${match.profile.name} (Score: ${match.score}, ${match.confidencePercent}%, Hunch: ${match.isHunch})")
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w("ChatViewModel", "Face recognition error: ${e.message}")
            }

            // Retrieve live ultrasonic distance from local hub or health repo
            val ultrasonicDist = LocalHardwareHubService.getLatestUltrasonicDistance()
                ?: healthRepo?.healthState?.value?.ultrasonicDist
            val distPair = formatDistanceDescription(ultrasonicDist)

            try {
                // Natural names for LLM reasoning (NO PERCENTAGES IN PROMPT so LLM does not speak numbers)
                val spokenNames = faceMatches.map { it.profile.name }
                val namesPhrase = when (spokenNames.size) {
                    0 -> null
                    1 -> spokenNames[0]
                    2 -> "${spokenNames[0]} and ${spokenNames[1]}"
                    else -> spokenNames.joinToString(", ")
                }

                val distHint = distPair?.let { " The ultrasonic depth sensor measures them at ${it.first}." } ?: ""
                val effectivePrompt = if (namesPhrase != null) {
                    val plural = if (faceMatches.size > 1) "people standing in front are recognized as $namesPhrase" else "person standing in front is recognized as $namesPhrase"
                    "$prompt. IMPORTANT: The $plural.$distHint Please explicitly mention $namesPhrase and their distance in your response, and describe what they are doing. Do NOT include any percentages or confidence scores."
                } else if (distPair != null) {
                    "$prompt. Nearest object distance from ultrasonic sensor: ${distPair.first}."
                } else {
                    prompt
                }

                val response = apiService.analyzeVision(
                    VisionRequest(image = dataUri, prompt = effectivePrompt, source = "phone")
                )

                if (response.isSuccessful && response.body() != null) {
                    val desc = response.body()?.description ?: "No description available."
                    var displayDesc = desc

                    if (faceMatches.isNotEmpty()) {
                        // In visual chat message, decorate each person with their percentage: e.g. "Mehul (86%)" or "Mehul (58%)"
                        for (match in faceMatches) {
                            val name = match.profile.name
                            val percentTag = "$name (${match.confidencePercent}%)"
                            if (displayDesc.contains(name, ignoreCase = true)) {
                                displayDesc = displayDesc.replace(Regex("\\b$name\\b", RegexOption.IGNORE_CASE), percentTag)
                            }
                        }

                        val mentionsName = faceMatches.any { displayDesc.contains(it.profile.name, ignoreCase = true) }
                        val mentionsDist = distPair != null && (displayDesc.contains(Regex("""\b(?:\d+\s*(?:cm|centimetre|centimeter|m|meter|metre)s?)\b""", RegexOption.IGNORE_CASE)))

                        if (!mentionsName) {
                            val prefix = if (faceMatches.size == 1) {
                                val m = faceMatches[0]
                                val distStr = distPair?.let { " is ${it.first} in front of you" } ?: " is in front of you"
                                "${m.profile.name} (${m.confidencePercent}%)$distStr."
                            } else {
                                val distStr = distPair?.let { " are ${it.first} in front of you" } ?: " are in front of you"
                                "${faceMatches.joinToString(" and ") { "${it.profile.name} (${it.confidencePercent}%)" }}$distStr."
                            }
                            displayDesc = "$prefix $displayDesc"
                        } else if (distPair != null && !mentionsDist) {
                            val distNote = if (faceMatches.size == 1) "They are ${distPair.first}." else "They are ${distPair.first}."
                            displayDesc = "$displayDesc $distNote"
                        }
                    } else if (distPair != null && !displayDesc.contains(Regex("""\b(?:\d+\s*(?:cm|centimetre|centimeter|m|meter|metre)s?)\b""", RegexOption.IGNORE_CASE))) {
                        displayDesc = "$displayDesc (Nearest distance: ${distPair.first})"
                    }

                    // TTS: Strip any percentages before speaking so accuracy is NEVER spoken aloud
                    val spokenDesc = sanitizeForSpeech(displayDesc)

                    addMessage(ChatMessage(sender = "ai", text = displayDesc, imageUrl = dataUri))
                    ttsManager.speak(spokenDesc)
                } else {
                    // Fallback when vision model does not return description
                    val displayFallback = if (faceMatches.isNotEmpty()) {
                        if (faceMatches.size == 1) {
                            val m = faceMatches[0]
                            val distStr = distPair?.let { " about ${it.first} away" } ?: ""
                            "${m.profile.name} (${m.confidencePercent}%)$distStr is standing in front of you."
                        } else {
                            val distStr = distPair?.let { " about ${it.first} away" } ?: ""
                            "${faceMatches.joinToString(" and ") { "${it.profile.name} (${it.confidencePercent}%)" }}$distStr are standing in front of you."
                        }
                    } else if (distPair != null) {
                        "An object is ${distPair.first} in front of you."
                    } else {
                        "Could not analyze the scene."
                    }
                    val spokenFallback = sanitizeForSpeech(displayFallback)
                    addMessage(ChatMessage(sender = "ai", text = displayFallback, imageUrl = dataUri))
                    ttsManager.speak(spokenFallback)
                }
            } catch (e: Exception) {
                val displayFallback = if (faceMatches.isNotEmpty()) {
                    if (faceMatches.size == 1) {
                        val m = faceMatches[0]
                        val distStr = distPair?.let { " about ${it.first} away" } ?: ""
                        if (m.isHunch) "Looks like ${m.profile.name} (${m.confidencePercent}%)$distStr standing in front of you."
                        else "${m.profile.name} (${m.confidencePercent}%)$distStr is standing in front of you."
                    } else {
                        val distStr = distPair?.let { " about ${it.first} away" } ?: ""
                        "${faceMatches.joinToString(" and ") { "${it.profile.name} (${it.confidencePercent}%)" }}$distStr are standing in front of you."
                    }
                } else if (distPair != null) {
                    "An object is ${distPair.first} in front of you."
                } else {
                    "Network error analyzing image."
                }
                val spokenFallback = sanitizeForSpeech(displayFallback)
                addMessage(ChatMessage(sender = "ai", text = displayFallback, imageUrl = dataUri))
                ttsManager.speak(spokenFallback)
            } finally {
                _uiState.update { it.copy(isProcessing = false) }
            }
        }
    }

    private suspend fun sendMessageInternal(text: String) {
        try {
            // The message being sent is already the last entry; the server adds it again itself.
            val past = _uiState.value.messages.dropLast(1).takeLast(8)
            val history = past.map { ChatMessageItem(role = if (it.sender == "user") "user" else "assistant", content = it.text) }
            val persona = PipelineSettings.persona
            val req = ChatRequest(message = text, history = history, persona = persona, systemPrompt = Personas.style(persona))
            val engine = PipelineSettings.pipeline
            if (engine.onLaptop && streamFromLaptop(engine, req)) return
            // The laptop was already tried above, so this goes straight to Groq.
            val response = apiService.chat(req, skipLaptop = if (engine.onLaptop) "1" else null)
            if (response.isSuccessful && response.body() != null) {
                val rawStr = response.body()!!.string()
                val aiText = try {
                    val json = JsonParser.parseString(rawStr).asJsonObject
                    json.get("response")?.asString ?: rawStr
                } catch (e: Exception) {
                    rawStr
                }
                addMessage(ChatMessage(sender = "ai", text = aiText))
                ttsManager.speak(aiText)
            } else {
                say("Sorry, I couldn't reach the server. Please try again.")
            }
        } catch (e: Exception) {
            Log.e("ChatViewModel", "Error sending chat message", e)
            say("I couldn't connect. Check the internet and try again.")
        } finally {
            _uiState.update { it.copy(isProcessing = false) }
        }
    }

    /**
     * Asks the laptop and speaks each sentence as soon as it is complete, instead of waiting for the
     * whole answer. Returns false if nothing came back, so the caller can ask Groq instead.
     */
    private suspend fun streamFromLaptop(engine: AiPipeline, req: ChatRequest): Boolean {
        val id = UUID.randomUUID().toString()
        val speaker = SentenceSpeaker()
        var shown = ""
        fun show(text: String) {
            shown = text
            _uiState.update { state ->
                val i = state.messages.indexOfFirst { it.id == id }
                val updated = if (i >= 0) state.messages.toMutableList().also { it[i] = it[i].copy(text = text) }
                else state.messages + ChatMessage(id = id, sender = "ai", text = text)
                state.copy(messages = updated)
            }
        }
        return try {
            val full = withContext(Dispatchers.IO) {
                var sofar = ""
                Laptop.streamChat(engine, Gson().toJson(req)) { piece ->
                    sofar += piece
                    speaker.add(piece)
                    show(sofar)
                }
            }
            if (full.isNotBlank()) show(full)
            speaker.finish(full)
            PipelineSettings.report("${engine.label} answered the last request.")
            true
        } catch (e: Exception) {
            val reason = (e as? EngineException)?.message ?: "${engine.label} could not be reached"
            Log.w("ChatViewModel", "Laptop stream failed: $reason", e)
            if (speaker.started) {
                // Part of the answer was already said; don't start over with a different one.
                speaker.finish(shown)
                PipelineSettings.report("$reason, so the last answer was cut short.")
                true
            } else {
                PipelineSettings.report("$reason, so Groq answered the last request.")
                false
            }
        }
    }

    /** Speaks text that arrives in pieces, one complete sentence at a time. */
    private inner class SentenceSpeaker {
        private val buffer = StringBuilder()
        private var spokenUpTo = 0
        var started = false
            private set

        private val sentenceEnd = Regex("""[.!?…](?=\s)|\n""")

        fun add(piece: String) {
            buffer.append(piece)
            while (true) {
                val rest = buffer.substring(spokenUpTo)
                val end = sentenceEnd.findAll(rest).firstOrNull { it.range.last + 1 >= 12 } ?: return
                val sentence = rest.substring(0, end.range.last + 1)
                spokenUpTo += sentence.length
                say(sentence)
            }
        }

        /** Says whatever is left. [full] is the final text, which can differ slightly from the pieces. */
        fun finish(full: String) {
            if (!started) {
                if (full.isNotBlank()) say(full)
                return
            }
            val rest = if (full.startsWith(buffer.substring(0, spokenUpTo))) full.substring(spokenUpTo) else buffer.substring(spokenUpTo)
            say(rest)
        }

        private fun say(text: String) {
            val clean = sanitizeForSpeech(text)
            if (clean.isBlank()) return
            if (started) ttsManager.speakNext(clean) else ttsManager.speak(clean)
            started = true
        }
    }

    override fun onCleared() {
        super.onCleared()
        try {
            speechRecognizer?.destroy()
            speechRecognizer = null
        } catch (e: Exception) {
            // ignore
        }
    }
}

class ChatViewModelFactory(
    private val apiService: VisionApiService,
    private val sseService: SseGhostClickService,
    private val ttsManager: TtsManager,
    private val vibrator: Vibrator,
    private val routerEngine: RouterEngine,
    private val healthRepo: DeviceHealthRepository? = null,
    private val faceMemoryRepo: FaceMemoryRepository? = null
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(ChatViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return ChatViewModel(apiService, sseService, ttsManager, vibrator, routerEngine, healthRepo, faceMemoryRepo) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
