package com.safemesh.ai.ui.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.safemesh.ai.SafeMeshApplication
import com.safemesh.ai.data.ble.BleRelayManager
import com.safemesh.ai.data.ble.BleRelayState
import com.safemesh.ai.data.ble.HopEvent
import com.safemesh.ai.data.ble.SosPacket
import com.safemesh.ai.data.model.EmergencyContact
import com.safemesh.ai.data.model.EmergencyResponse
import com.safemesh.ai.data.model.LocationData
import com.safemesh.ai.data.repository.EmergencyRepository
import com.safemesh.ai.data.sensor.FallDetectionManager
import com.safemesh.ai.data.sensor.FallPhase
import com.safemesh.ai.data.sensor.VoiceDistressManager
import com.safemesh.ai.data.sensor.VoiceState
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

sealed class SosUiState {
    object Idle : SosUiState()
    data class CountingDown(val secondsRemaining: Int, val reason: String) : SosUiState()
    data class Dispatching(val reason: String, val locationStatus: String) : SosUiState()
    data class Delivered(val response: EmergencyResponse, val locationData: LocationData?) : SosUiState()
    data class Error(val message: String) : SosUiState()
}

class EmergencyViewModel(
    application: Application,
    private val repository: EmergencyRepository
) : AndroidViewModel(application) {

    val contacts: StateFlow<List<EmergencyContact>> = repository.contactsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val userName: StateFlow<String> = repository.userNameFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "User")

    val backendUrl: StateFlow<String> = repository.backendUrlFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "http://10.0.2.2:3001/")

    private val _sosState = MutableStateFlow<SosUiState>(SosUiState.Idle)
    val sosState: StateFlow<SosUiState> = _sosState.asStateFlow()

    // Hardware Sensor Manager for Fall Detection
    val fallDetectionManager = FallDetectionManager(
        context = application.applicationContext,
        scope = viewModelScope,
        onFallDetected = { reason ->
            if (_sosState.value is SosUiState.Idle) {
                startSosCountdown(reason)
            }
        }
    )

    // Voice Distress Recognition Manager
    val voiceDistressManager = VoiceDistressManager(
        context = application.applicationContext,
        onDistressDetected = { reason ->
            if (_sosState.value is SosUiState.Idle) {
                startSosCountdown(reason)
            }
        }
    )

    // Shared Bluetooth Low Energy Mesh Relay Manager (shared with SafeMeshForegroundService)
    val bleRelayManager: BleRelayManager = (application as SafeMeshApplication).bleRelayManager

    init {
        viewModelScope.launch {
            bleRelayManager.incomingSosPackets.collect { packet ->
                if (_sosState.value is SosUiState.Idle) {
                    val locInfo = if (packet.latitude != null) " with GPS" else ""
                    startSosCountdown(reason = "BLE Mesh SOS (Hop ${packet.hopCount}$locInfo)")
                }
            }
        }
    }

    val isSensorMonitoring: StateFlow<Boolean> = fallDetectionManager.isMonitoring
    val liveMagnitude: StateFlow<Float> = fallDetectionManager.liveMagnitude
    val liveGyroscopeMagnitude: StateFlow<Float> = fallDetectionManager.liveGyroscopeMagnitude
    val hasAccelerometer: StateFlow<Boolean> = fallDetectionManager.hasAccelerometer
    val hasGyroscope: StateFlow<Boolean> = fallDetectionManager.hasGyroscope
    val fallPhase: StateFlow<FallPhase> = fallDetectionManager.fallPhase

    // Voice State Flows
    val voiceState: StateFlow<VoiceState> = voiceDistressManager.voiceState
    val isVoiceSupported: StateFlow<Boolean> = voiceDistressManager.isVoiceSupported
    val lastDetectedPhrase: StateFlow<String> = voiceDistressManager.lastDetectedPhrase

    // BLE Mesh Relay State Flows
    val bleRelayState: StateFlow<BleRelayState> = bleRelayManager.bleRelayState
    val bleErrorMessage: StateFlow<String?> = bleRelayManager.errorMessage
    val bleHopLog: StateFlow<List<HopEvent>> = bleRelayManager.hopLog
    val bleTotalHops: StateFlow<Int> = bleRelayManager.totalHopsRelayed
    val isBleScanning: StateFlow<Boolean> = bleRelayManager.isScanning
    val isBleAdvertising: StateFlow<Boolean> = bleRelayManager.isAdvertising

    private var countdownJob: Job? = null
    private var dispatchJob: Job? = null
    private var lastCapturedLocation: LocationData? = null

    fun toggleSensorMonitoring(enable: Boolean) {
        if (enable) {
            fallDetectionManager.startMonitoring()
        } else {
            fallDetectionManager.stopMonitoring()
        }
    }

    fun toggleVoiceListening(enable: Boolean) {
        if (enable) {
            voiceDistressManager.startListening()
        } else {
            voiceDistressManager.stopListening()
        }
    }

    fun startSosCountdown(reason: String = "Manual SOS Trigger") {
        if (_sosState.value !is SosUiState.Idle) {
            return
        }

        countdownJob?.cancel()
        _sosState.value = SosUiState.CountingDown(secondsRemaining = 10, reason = reason)

        countdownJob = viewModelScope.launch {
            for (sec in 9 downTo 0) {
                delay(1000)
                val current = _sosState.value
                if (current is SosUiState.CountingDown) {
                    if (sec > 0) {
                        _sosState.value = current.copy(secondsRemaining = sec)
                    } else {
                        countdownJob = null
                        executeDispatch(reason)
                        break
                    }
                } else {
                    break
                }
            }
        }
    }

    fun cancelSos() {
        countdownJob?.cancel()
        countdownJob = null
        dispatchJob?.cancel()
        dispatchJob = null
        lastCapturedLocation = null
        _sosState.value = SosUiState.Idle
    }

    fun sendNow(reason: String) {
        if (_sosState.value is SosUiState.Dispatching) return
        countdownJob?.cancel()
        countdownJob = null
        executeDispatch(reason)
    }

    private fun executeDispatch(reason: String) {
        dispatchJob?.cancel()
        dispatchJob = viewModelScope.launch {
            _sosState.value = SosUiState.Dispatching(reason = reason, locationStatus = "Acquiring GPS location...")

            // 1. Get GPS Location
            val locationResult = repository.getLocation()
            if (!isActive) return@launch
            lastCapturedLocation = locationResult.getOrNull()

            _sosState.value = SosUiState.Dispatching(
                reason = reason,
                locationStatus = if (lastCapturedLocation != null) "Location acquired. Contacting server..." else "Location unavailable. Contacting server..."
            )

            // 2. Try real network dispatch
            val dispatchResult = repository.dispatchEmergency(
                reason = reason,
                location = lastCapturedLocation
            )
            if (!isActive) return@launch

            dispatchResult.fold(
                onSuccess = { response ->
                    _sosState.value = SosUiState.Delivered(
                        response = response,
                        locationData = lastCapturedLocation
                    )
                    // Also broadcast via BLE mesh so nearby phones are alerted
                    broadcastSosViaBle(includeGps = lastCapturedLocation != null)
                },
                onFailure = { error ->
                    // 3. Network failed — fall back to BLE mesh relay
                    _sosState.value = SosUiState.Dispatching(
                        reason = reason,
                        locationStatus = "No internet. Broadcasting SOS via BLE mesh..."
                    )
                    delay(800)
                    if (!isActive) return@launch
                    broadcastSosViaBle(includeGps = lastCapturedLocation != null)

                    // Show error with BLE fallback info
                    _sosState.value = SosUiState.Error(
                        message = "Network dispatch failed: ${error.localizedMessage ?: "Network error"}.\nSOS broadcast via BLE mesh — nearby SafeMesh phones will relay."
                    )
                }
            )
            dispatchJob = null
        }
    }

    fun resetSosState() {
        countdownJob?.cancel()
        countdownJob = null
        dispatchJob?.cancel()
        dispatchJob = null
        _sosState.value = SosUiState.Idle
    }

    fun addContact(name: String, phone: String, relation: String) {
        viewModelScope.launch {
            val newContact = EmergencyContact(
                id = System.currentTimeMillis().toString(),
                name = name,
                phone = phone,
                relation = relation.ifBlank { "Contact" }
            )
            repository.addContact(newContact)
        }
    }

    fun removeContact(id: String) {
        viewModelScope.launch {
            repository.removeContact(id)
        }
    }

    fun updateUserName(name: String) {
        viewModelScope.launch {
            repository.updateUserName(name)
        }
    }

    fun updateBackendUrl(url: String) {
        viewModelScope.launch {
            repository.updateBackendUrl(url)
        }
    }

    fun toggleBleRelay(enable: Boolean) {
        if (enable) {
            bleRelayManager.startScanning()
        } else {
            bleRelayManager.stop()
        }
    }

    fun broadcastSosViaBle(includeGps: Boolean = false) {
        val lat = if (includeGps) lastCapturedLocation?.latitude else null
        val lon = if (includeGps) lastCapturedLocation?.longitude else null
        val packet = SosPacket.create(hasGps = includeGps && lat != null && lon != null, latitude = lat, longitude = lon)
        bleRelayManager.startSosAdvertise(packet)
    }

    fun stopBleAdvertising() {
        bleRelayManager.stopAdvertising()
    }

    fun clearBleLog() {
        bleRelayManager.clearLog()
    }

    override fun onCleared() {
        super.onCleared()
        fallDetectionManager.stopMonitoring()
        voiceDistressManager.stopListening()
    }
}

class EmergencyViewModelFactory(
    private val application: Application,
    private val repository: EmergencyRepository
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(EmergencyViewModel::class.java)) {
            return EmergencyViewModel(application, repository) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
