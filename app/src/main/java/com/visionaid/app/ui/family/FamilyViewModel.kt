package com.visionaid.app.ui.family

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.telephony.SmsManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.visionaid.app.data.model.FamilyMember
import com.visionaid.app.data.model.SosRequest
import com.visionaid.app.data.remote.VisionApiService
import com.visionaid.app.util.TtsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.coroutines.resume

data class FamilyUiState(
    val members: List<FamilyMember> = emptyList(),
    val isSosActive: Boolean = false,
    val isLoading: Boolean = false,
    val lastSosStatus: String? = null
)

class FamilyViewModel(
    private val apiService: VisionApiService,
    private val ttsManager: TtsManager,
    private val fusedLocationClient: FusedLocationProviderClient,
    private val vibrator: Vibrator
) : ViewModel() {

    private val tag = "FamilyViewModel"
    private val gson = Gson()
    private val _uiState = MutableStateFlow(FamilyUiState())
    val uiState: StateFlow<FamilyUiState> = _uiState.asStateFlow()

    init {
        loadMembers()
    }

    fun loadMembers() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            try {
                val res = apiService.getFamilyMembers()
                if (res.isSuccessful && res.body() != null) {
                    val list = res.body() ?: emptyList()
                    _uiState.update { it.copy(members = list, isLoading = false) }
                } else {
                    _uiState.update { it.copy(isLoading = false) }
                }
            } catch (e: Exception) {
                Log.w(tag, "Failed to load members from cloud, keeping local state: ${e.message}")
                _uiState.update { it.copy(isLoading = false) }
            }
        }
    }

    fun addMember(name: String, phone: String, context: Context? = null) {
        val newMember = FamilyMember(id = null, name = name.trim(), phone = phone.trim())
        val updated = _uiState.value.members.toMutableList().apply { add(newMember) }
        _uiState.update { it.copy(members = updated) }

        if (context != null) {
            saveLocalContacts(context, updated)
        }

        viewModelScope.launch {
            try {
                apiService.addFamilyMember(newMember)
                loadMembers()
            } catch (e: Exception) {
                Log.w(tag, "Could not sync new member with backend: ${e.message}")
            }
        }
    }

    private fun saveLocalContacts(context: Context, list: List<FamilyMember>) {
        try {
            val prefs = context.getSharedPreferences("visionaid_contacts_cache", Context.MODE_PRIVATE)
            prefs.edit().putString("cached_contacts", gson.toJson(list)).apply()
        } catch (e: Exception) {
            Log.e(tag, "Failed to save local contacts cache: ${e.message}")
        }
    }

    fun getLocalContacts(context: Context): List<FamilyMember> {
        return try {
            val prefs = context.getSharedPreferences("visionaid_contacts_cache", Context.MODE_PRIVATE)
            val json = prefs.getString("cached_contacts", null)
            if (!json.isNullOrBlank()) {
                val type = object : TypeToken<List<FamilyMember>>() {}.type
                gson.fromJson<List<FamilyMember>>(json, type) ?: emptyList()
            } else {
                emptyList()
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun fetchBestLocation(context: Context): Location? {
        // 1. Try immediate cached locations from LocationManager (0ms latency)
        try {
            val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            if (locationManager != null) {
                val providers = listOf(
                    LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER,
                    LocationManager.PASSIVE_PROVIDER
                )
                var bestCachedLoc: Location? = null
                for (provider in providers) {
                    try {
                        val loc = locationManager.getLastKnownLocation(provider)
                        if (loc != null) {
                            if (bestCachedLoc == null || loc.accuracy < bestCachedLoc.accuracy) {
                                bestCachedLoc = loc
                            }
                        }
                    } catch (e: Exception) { }
                }
                if (bestCachedLoc != null) {
                    Log.i(tag, "Found immediate cached location from LocationManager: ${bestCachedLoc.latitude}, ${bestCachedLoc.longitude} (accuracy: ${bestCachedLoc.accuracy}m)")
                    return bestCachedLoc
                }
            }
        } catch (e: Exception) {
            Log.w(tag, "LocationManager lastKnownLocation error: ${e.message}")
        }

        // 2. Try FusedLocationClient lastLocation (async with 1.5s timeout)
        try {
            val lastFused = withTimeoutOrNull(1500) {
                suspendCancellableCoroutine<Location?> { cont ->
                    fusedLocationClient.lastLocation
                        .addOnSuccessListener { loc ->
                            if (cont.isActive) cont.resume(loc)
                        }
                        .addOnFailureListener {
                            if (cont.isActive) cont.resume(null)
                        }
                }
            }
            if (lastFused != null) {
                Log.i(tag, "Found FusedLocationClient lastLocation: ${lastFused.latitude}, ${lastFused.longitude}")
                return lastFused
            }
        } catch (e: Exception) {
            Log.w(tag, "FusedLocation lastLocation error: ${e.message}")
        }

        // 3. Request fresh current location with BALANCED power accuracy (timeout 3.5s)
        try {
            val freshLoc = withTimeoutOrNull(3500) {
                suspendCancellableCoroutine<Location?> { cont ->
                    val cts = CancellationTokenSource()
                    fusedLocationClient.getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, cts.token)
                        .addOnSuccessListener { loc ->
                            if (cont.isActive) cont.resume(loc)
                        }
                        .addOnFailureListener {
                            if (cont.isActive) cont.resume(null)
                        }
                    cont.invokeOnCancellation { cts.cancel() }
                }
            }
            if (freshLoc != null) {
                Log.i(tag, "Obtained fresh location: ${freshLoc.latitude}, ${freshLoc.longitude}")
                return freshLoc
            }
        } catch (e: Exception) {
            Log.w(tag, "FusedLocation getCurrentLocation error: ${e.message}")
        }

        return null
    }

    private suspend fun getAddressFromCoordinates(context: Context, lat: Double, lng: Double): String? = withContext(Dispatchers.IO) {
        // Step 1: Try Android Geocoder
        try {
            if (Geocoder.isPresent()) {
                val geocoder = Geocoder(context, Locale.getDefault())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val geocodeResult = withTimeoutOrNull(2500) {
                        suspendCancellableCoroutine<String?> { cont ->
                            geocoder.getFromLocation(lat, lng, 1, object : Geocoder.GeocodeListener {
                                override fun onGeocode(addresses: MutableList<Address>) {
                                    val addr = addresses.firstOrNull()?.getAddressLine(0)
                                    if (cont.isActive) cont.resume(addr)
                                }
                                override fun onError(errorMessage: String?) {
                                    if (cont.isActive) cont.resume(null)
                                }
                            })
                        }
                    }
                    if (!geocodeResult.isNullOrBlank()) return@withContext geocodeResult
                } else {
                    @Suppress("DEPRECATION")
                    val addresses = geocoder.getFromLocation(lat, lng, 1)
                    val addr = addresses?.firstOrNull()?.getAddressLine(0)
                    if (!addr.isNullOrBlank()) return@withContext addr
                }
            }
        } catch (e: Exception) {
            Log.w(tag, "Android Geocoder error: ${e.message}")
        }

        // Step 2: Fallback to direct reverse geocoding via OpenStreetMap Nominatim
        try {
            val url = URL("https://nominatim.openstreetmap.org/reverse?format=json&lat=$lat&lon=$lng&zoom=18&addressdetails=1")
            val conn = url.openConnection() as HttpURLConnection
            conn.setRequestProperty("User-Agent", "VisionAID-App/1.0")
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            conn.requestMethod = "GET"
            if (conn.responseCode == 200) {
                val responseText = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(responseText)
                val displayName = json.optString("display_name", "")
                if (displayName.isNotBlank()) {
                    Log.i(tag, "Resolved address via Nominatim: $displayName")
                    return@withContext displayName
                }
            }
        } catch (e: Exception) {
            Log.w(tag, "Nominatim reverse geocode error: ${e.message}")
        }

        null
    }

    @SuppressLint("MissingPermission")
    fun sendEmergencySos(context: Context, username: String) {
        if (_uiState.value.isSosActive) return
        _uiState.update { it.copy(isSosActive = true, lastSosStatus = "Fetching GPS coordinates & address...") }

        // SOS Morse code vibration (... --- ...)
        val sosPattern = longArrayOf(0, 300, 150, 300, 150, 300, 300, 700, 200, 700, 200, 700, 300, 300, 150, 300, 150, 300)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createWaveform(sosPattern, -1))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(sosPattern, -1)
        }

        ttsManager.speak("Emergency SOS activated. Fetching your location and alerting contacts.")

        // Make sure we have contacts
        var contacts = _uiState.value.members
        if (contacts.isEmpty()) {
            contacts = getLocalContacts(context)
            if (contacts.isNotEmpty()) {
                _uiState.update { it.copy(members = contacts) }
            }
        }

        viewModelScope.launch {
            var latitude: Double? = null
            var longitude: Double? = null
            var addressText: String? = null

            val hasLocationPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

            if (hasLocationPerm) {
                try {
                    val loc = fetchBestLocation(context)
                    if (loc != null) {
                        latitude = loc.latitude
                        longitude = loc.longitude
                        Log.i(tag, "Resolved live GPS coordinates: $latitude, $longitude (Accuracy: ${loc.accuracy}m)")

                        // Reverse-geocode coordinates to street address
                        addressText = getAddressFromCoordinates(context, loc.latitude, loc.longitude)
                        if (addressText != null) {
                            Log.i(tag, "Resolved Street Address: $addressText")
                        }
                    } else {
                        Log.w(tag, "Could not resolve GPS location from any provider")
                    }
                } catch (e: Exception) {
                    Log.w(tag, "Error during location/address retrieval: ${e.message}")
                }
            }

            // Build comprehensive emergency message with proper address + coordinates + live map link
            val messageText = buildString {
                append("EMERGENCY SOS from ").append(username).append("!\n")
                append("I need immediate assistance.\n\n")
                if (!addressText.isNullOrBlank()) {
                    append("📍 Address: ").append(addressText).append("\n\n")
                }
                if (latitude != null && longitude != null) {
                    append("🌐 Coordinates: ").append(String.format(Locale.US, "%.6f, %.6f", latitude, longitude)).append("\n")
                    append("🗺️ Live Map: https://maps.google.com/?q=").append(latitude).append(",").append(longitude)
                } else {
                    append("Please contact or locate me as soon as possible.")
                }
            }

            Log.i(tag, "Prepared SOS Message:\n" + messageText)

            // Send Direct Background Multi-part SMS to all assigned emergency contacts
            var smsCount = 0
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED) {
                val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    context.getSystemService(SmsManager::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    SmsManager.getDefault()
                }

                for (member in contacts) {
                    val cleanPhone = member.phone.trim().replace(" ", "").replace("-", "")
                    if (cleanPhone.isNotBlank()) {
                        try {
                            val parts = smsManager.divideMessage(messageText)
                            if (parts.size > 1) {
                                smsManager.sendMultipartTextMessage(cleanPhone, null, parts, null, null)
                            } else {
                                smsManager.sendTextMessage(cleanPhone, null, messageText, null, null)
                            }
                            smsCount++
                            Log.i(tag, "SOS Multi-part SMS dispatched successfully to ${member.name} ($cleanPhone)")
                        } catch (e: Exception) {
                            Log.e(tag, "Failed to send SMS to $cleanPhone: ${e.message}")
                        }
                    }
                }
            } else {
                Log.w(tag, "SEND_SMS permission not granted. Cannot send background SMS.")
            }

            // Sync with backend API for cloud alerts
            if (latitude != null && longitude != null) {
                try {
                    apiService.sendSos(SosRequest(latitude, longitude, username))
                    Log.i(tag, "SOS dispatched to cloud API successfully")
                } catch (e: Exception) {
                    Log.w(tag, "Cloud API SOS failed: ${e.message}")
                }
            }

            val resultStatus = if (smsCount > 0) {
                val addrSnippet = addressText?.take(30)?.let { "at $it..." } ?: "with coordinates"
                "SOS sent to $smsCount contact(s) $addrSnippet"
            } else if (contacts.isEmpty()) {
                "SOS dispatched to cloud. Add a phone number in Contacts to enable SMS."
            } else {
                "SOS dispatched! (Grant SMS permission in settings for direct texts)"
            }

            _uiState.update { it.copy(lastSosStatus = resultStatus) }

            // Auto-reset active flag after 8 seconds
            kotlinx.coroutines.delay(8000)
            _uiState.update { it.copy(isSosActive = false) }
        }
    }
}

class FamilyViewModelFactory(
    private val apiService: VisionApiService,
    private val ttsManager: TtsManager,
    private val fusedLocationClient: FusedLocationProviderClient,
    private val vibrator: Vibrator
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(FamilyViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return FamilyViewModel(apiService, ttsManager, fusedLocationClient, vibrator) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
