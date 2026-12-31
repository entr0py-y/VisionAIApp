package com.visionaid.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Vibrator
import android.os.VibratorManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.google.android.gms.location.LocationServices
import com.visionaid.app.data.remote.LocalHardwareHubService
import com.visionaid.app.data.remote.NetworkClient
import com.visionaid.app.data.remote.PipelineSettings
import com.visionaid.app.data.remote.SseGhostClickService
import com.visionaid.app.data.repository.DeviceHealthRepository
import com.visionaid.app.domain.router.RouterEngine
import com.visionaid.app.ui.MainScreen
import com.visionaid.app.ui.chat.ChatViewModel
import com.visionaid.app.ui.chat.ChatViewModelFactory
import com.visionaid.app.ui.family.FamilyViewModel
import com.visionaid.app.ui.family.FamilyViewModelFactory
import com.visionaid.app.ui.home.HomeViewModel
import com.visionaid.app.ui.home.HomeViewModelFactory
import com.visionaid.app.ui.mobility.MobilityViewModel
import com.visionaid.app.ui.mobility.MobilityViewModelFactory
import com.visionaid.app.ui.theme.VisionAIDTheme
import com.visionaid.app.ui.vision.VisionViewModel
import com.visionaid.app.ui.vision.VisionViewModelFactory
import com.visionaid.app.util.TtsManager
import com.visionaid.app.data.face.FaceMemoryRepository
import com.visionaid.app.data.face.FaceRecognitionManager
import com.visionaid.app.ui.face.PeopleViewModel
import com.visionaid.app.ui.face.PeopleViewModelFactory

class MainActivity : ComponentActivity() {

    private lateinit var ttsManager: TtsManager
    
    // Core Dependencies
    private val sseService = SseGhostClickService()
    private val healthRepo = DeviceHealthRepository(NetworkClient.apiService)
    private val routerEngine = RouterEngine(NetworkClient.apiService)
    private val recognitionManager by lazy { FaceRecognitionManager(applicationContext) }
    private val faceMemoryRepo by lazy { FaceMemoryRepository(applicationContext, recognitionManager) }

    private val peopleViewModel: PeopleViewModel by viewModels {
        PeopleViewModelFactory(faceMemoryRepo, ttsManager)
    }

    // ViewModels generated dynamically tracking process dependencies
    private val homeViewModel: HomeViewModel by viewModels {
        HomeViewModelFactory(healthRepo, NetworkClient.apiService, sseService, applicationContext)
    }

    private val visionViewModel: VisionViewModel by viewModels {
        VisionViewModelFactory(NetworkClient.apiService, ttsManager)
    }

    private val mobilityViewModel: MobilityViewModel by viewModels {
        MobilityViewModelFactory(
            NetworkClient.apiService, 
            ttsManager, 
            LocationServices.getFusedLocationProviderClient(this)
        )
    }

    private val familyViewModel: FamilyViewModel by viewModels {
        val vibrator = getVibratorInstance()
        FamilyViewModelFactory(
            NetworkClient.apiService, 
            ttsManager, 
            LocationServices.getFusedLocationProviderClient(this),
            vibrator
        )
    }

    private val chatViewModel: ChatViewModel by viewModels {
        ChatViewModelFactory(
            apiService = NetworkClient.apiService,
            sseService = sseService,
            ttsManager = ttsManager,
            vibrator = getVibratorInstance(),
            routerEngine = routerEngine,
            healthRepo = healthRepo,
            faceMemoryRepo = faceMemoryRepo
        )
    }

    /** Some phones hold other makers' apps at 60 Hz unless asked; 120 Hz makes movement much smoother. */
    private fun askForSmoothRefresh() {
        val screen = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else @Suppress("DEPRECATION") windowManager.defaultDisplay
        val now = screen?.mode ?: return
        val best = screen.supportedModes
            .filter { it.physicalWidth == now.physicalWidth && it.physicalHeight == now.physicalHeight && it.refreshRate <= 121f }
            .maxByOrNull { it.refreshRate } ?: return
        window.attributes = window.attributes.apply { preferredDisplayModeId = best.modeId }
    }

    private fun getVibratorInstance(): Vibrator {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vibratorManager = getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager
            vibratorManager.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(VIBRATOR_SERVICE) as Vibrator
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PipelineSettings.init(applicationContext)
        enableEdgeToEdge()
        askForSmoothRefresh()
        
        ttsManager = TtsManager(this)

        // Start Local Hardware Hub Service (Embedded WebSocket Server on port 8888)
        val hubIntent = Intent(this, LocalHardwareHubService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(hubIntent)
        } else {
            startService(hubIntent)
        }

        // Runtime Permissions Request (Camera, Audio, Location)
        val requestPermissionLauncher = registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { permissions ->
            // Handle permission results if needed
        }

        val permissionsToRequest = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.SEND_SMS
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissionsToRequest.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        requestPermissionLauncher.launch(permissionsToRequest.toTypedArray())

        setContent {
            val uiState by homeViewModel.uiState.collectAsState()
            
            VisionAIDTheme(darkTheme = uiState.isDarkTheme) {
                MainScreen(
                    viewModel = homeViewModel, 
                    chatViewModel = chatViewModel,
                    visionViewModel = visionViewModel,
                    peopleViewModel = peopleViewModel,
                    familyViewModel = familyViewModel,
                    ttsManager = ttsManager,
                    recognitionManager = recognitionManager,
                    vibrator = getVibratorInstance()
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        ttsManager.shutdown()
        recognitionManager.close()
    }
}
