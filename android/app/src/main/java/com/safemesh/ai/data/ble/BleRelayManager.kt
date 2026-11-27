package com.safemesh.ai.data.ble

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private const val TAG = "BleRelayManager"

/**
 * Lifecycle states for the BLE relay subsystem.
 */
enum class BleRelayState {
    /** BLE relay not started */
    OFF,
    /** Hardware does not support BLE */
    NO_BLE_SUPPORT,
    /** Required runtime permissions not granted */
    PERMISSIONS_REQUIRED,
    /** Bluetooth adapter is off */
    BLUETOOTH_OFF,
    /** Actively scanning for incoming SOS packets */
    SCANNING,
    /** Actively advertising an SOS packet as originator or relay */
    ADVERTISING,
    /** Both advertising and scanning (relay mode active) */
    RELAY_ACTIVE,
    /** Non-fatal error with explanation */
    ERROR
}

/**
 * Manages BLE advertising and scanning for the SafeMesh AI SOS relay prototype.
 *
 * Responsibilities:
 * - Advertise SOS packets over BLE as manufacturer-specific data (no GATT connection needed)
 * - Scan for incoming SOS packets from nearby SafeMesh phones
 * - Suppress duplicate packets using a circular seen-ID cache
 * - Enforce hop limit (MAX_HOPS = 3) to prevent relay loops
 * - Expire packets older than TTL (5 minutes)
 * - Expose state flows for UI observation
 *
 * Privacy constraints:
 * - No PII, username, contacts, or phone numbers transmitted via BLE
 * - GPS coordinates included only when caller explicitly provides them
 *
 * Limitations (Phase 1 foreground prototype):
 * - Scanning and advertising require the Safety screen to be open
 * - Advertising may auto-stop on some OEM devices after ~3 minutes
 * - BLE range is typically 10–30m, not a wide-area mesh
 * - No encryption or authentication in this phase
 */
class BleRelayManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onSosPacketReceived: ((SosPacket) -> Unit)? = null
) {

    // BLE system services — may be null on devices without BLE hardware
    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter

    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var scanCallback: ScanCallback? = null
    private var currentAdvertisedPacket: SosPacket? = null

    // Circular deduplication cache: keeps last 64 seen packet IDs (FIFO eviction)
    private val seenPacketIds = ArrayDeque<Int>(64)
    private val seenPacketIdSet = HashSet<Int>(64)

    // Jobs for lifecycle management
    private var advertiseRefreshJob: Job? = null

    // State flows exposed to ViewModel/UI
    private val _bleRelayState = MutableStateFlow(BleRelayState.OFF)
    val bleRelayState: StateFlow<BleRelayState> = _bleRelayState.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _hopLog = MutableStateFlow<List<HopEvent>>(emptyList())
    val hopLog: StateFlow<List<HopEvent>> = _hopLog.asStateFlow()

    private val _totalHopsRelayed = MutableStateFlow(0)
    val totalHopsRelayed: StateFlow<Int> = _totalHopsRelayed.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _isAdvertising = MutableStateFlow(false)
    val isAdvertising: StateFlow<Boolean> = _isAdvertising.asStateFlow()

    private val _incomingSosPackets = MutableSharedFlow<SosPacket>(extraBufferCapacity = 16)
    val incomingSosPackets: SharedFlow<SosPacket> = _incomingSosPackets.asSharedFlow()

    /** True if the device has BLE hardware */
    val hasBleSupport: Boolean
        get() = context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) &&
                bluetoothAdapter != null

    /** True if BLE adapter is enabled */
    val isBluetoothEnabled: Boolean
        get() {
            return try {
                bluetoothAdapter?.isEnabled == true
            } catch (e: SecurityException) {
                false
            }
        }

    /** True if device supports BLE peripheral/advertising mode */
    val canAdvertise: Boolean
        get() {
            return try {
                bluetoothAdapter?.isMultipleAdvertisementSupported == true
            } catch (e: SecurityException) {
                false
            }
        }

    // ──────────────────────────────────────────────────────────
    // Public API
    // ──────────────────────────────────────────────────────────

    /**
     * Start scanning for incoming SOS packets from nearby SafeMesh phones.
     * Safe to call repeatedly — stops existing scan before starting a new one.
     */
    fun startScanning() {
        val error = preflight()
        if (error != null) {
            Log.d(TAG, "Preflight check failed: $error")
            return
        }

        stopScanning()

        val bleScanner = bluetoothAdapter?.bluetoothLeScanner
        if (bleScanner == null) {
            setError("Bluetooth LE scanner unavailable. Ensure Bluetooth is enabled.")
            return
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handleScanResult(result)
            }

            override fun onScanFailed(errorCode: Int) {
                Log.w(TAG, "BLE scan failed with code: $errorCode")
                val msg = when (errorCode) {
                    ScanCallback.SCAN_FAILED_ALREADY_STARTED -> "Scan already active."
                    ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "App registration failed. Restart Bluetooth."
                    ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED -> "BLE scanning not supported on this device."
                    ScanCallback.SCAN_FAILED_INTERNAL_ERROR -> "BLE internal error. Try toggling Bluetooth."
                    else -> "BLE scan failed (code $errorCode)."
                }
                setError(msg)
                _isScanning.value = false
                updateCompositeState()
            }
        }

        try {
            // Pass null filter so OEM hardware ScanFilter bugs do not drop 0xFFFE manufacturer beacons;
            // handleScanResult() performs exact software filtering on MANUFACTURER_ID + magic bytes.
            bleScanner.startScan(null, settings, cb)
            scanner = bleScanner
            scanCallback = cb
            _isScanning.value = true
            _errorMessage.value = null
            updateCompositeState()
            Log.i(TAG, "BLE scan started — listening for SafeMesh SOS packets")
        } catch (e: SecurityException) {
            setError("Bluetooth permission denied. Grant 'Nearby Devices' permission.")
            Log.w(TAG, "SecurityException starting scan: ${e.message}")
        } catch (e: Exception) {
            setError("Failed to start BLE scan: ${e.message}")
            Log.e(TAG, "Exception starting scan", e)
        }
    }

    /**
     * Advertise an SOS packet. Stops any existing advertisement first.
     * Re-advertises every 120s to counteract OEM auto-stop behaviour.
     *
     * [packet] The SosPacket to broadcast. Should be created via SosPacket.create().
     */
    fun startSosAdvertise(packet: SosPacket) {
        if (!hasBleSupport) {
            setError("BLE hardware not available on this device.")
            return
        }
        if (!hasPermissions()) {
            _bleRelayState.value = BleRelayState.PERMISSIONS_REQUIRED
            return
        }
        if (!isBluetoothEnabled) {
            setError("Bluetooth is turned off. Enable Bluetooth and try again.")
            return
        }
        if (!canAdvertise) {
            setError("This device does not support BLE advertising (peripheral mode). Cannot originate SOS via BLE.")
            return
        }

        // Loopback suppression: mark our own originated packet as seen so this device's scanner ignores it
        if (!seenPacketIdSet.contains(packet.packetId)) {
            if (seenPacketIds.size >= 64) {
                val evicted = seenPacketIds.removeFirst()
                seenPacketIdSet.remove(evicted)
            }
            seenPacketIds.addLast(packet.packetId)
            seenPacketIdSet.add(packet.packetId)
        }

        stopAdvertising()
        currentAdvertisedPacket = packet
        doAdvertise(packet)

        // Re-advertise every 120s in case OEM silently stops advertising
        advertiseRefreshJob?.cancel()
        advertiseRefreshJob = scope.launch(Dispatchers.Main) {
            delay(120_000)
            currentAdvertisedPacket?.let { doAdvertise(it) }
        }
    }

    /**
     * Stop BLE scanning.
     */
    fun stopScanning() {
        val cb = scanCallback ?: return
        try {
            scanner?.stopScan(cb)
        } catch (e: SecurityException) {
            Log.w(TAG, "SecurityException stopping scan: ${e.message}")
        } catch (e: Exception) {
            Log.w(TAG, "Exception stopping scan: ${e.message}")
        } finally {
            scanner = null
            scanCallback = null
            _isScanning.value = false
            updateCompositeState()
        }
    }

    /**
     * Stop BLE advertising.
     */
    fun stopAdvertising() {
        advertiseRefreshJob?.cancel()
        advertiseRefreshJob = null
        val cb = advertiseCallback ?: return
        try {
            advertiser?.stopAdvertising(cb)
        } catch (e: SecurityException) {
            Log.w(TAG, "SecurityException stopping advertise: ${e.message}")
        } catch (e: Exception) {
            Log.w(TAG, "Exception stopping advertise: ${e.message}")
        } finally {
            advertiser = null
            advertiseCallback = null
            currentAdvertisedPacket = null
            _isAdvertising.value = false
            updateCompositeState()
        }
    }

    /**
     * Stop all BLE activity (scanning + advertising). Call from ViewModel.onCleared().
     */
    fun stop() {
        stopScanning()
        stopAdvertising()
        _bleRelayState.value = BleRelayState.OFF
        _errorMessage.value = null
        Log.i(TAG, "BleRelayManager stopped")
    }

    /**
     * Clear the hop log and deduplication cache. Useful for testing.
     */
    fun clearLog() {
        _hopLog.value = emptyList()
        _totalHopsRelayed.value = 0
        seenPacketIds.clear()
        seenPacketIdSet.clear()
    }

    // ──────────────────────────────────────────────────────────
    // Internal helpers
    // ──────────────────────────────────────────────────────────

    private fun preflight(): String? {
        if (!hasBleSupport) {
            _bleRelayState.value = BleRelayState.NO_BLE_SUPPORT
            return "BLE hardware not available."
        }
        if (!hasPermissions()) {
            _bleRelayState.value = BleRelayState.PERMISSIONS_REQUIRED
            return "Bluetooth permissions not granted."
        }
        if (!isBluetoothEnabled) {
            _bleRelayState.value = BleRelayState.BLUETOOTH_OFF
            return "Bluetooth is off."
        }
        return null
    }

    private fun hasPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                    PackageManager.PERMISSION_GRANTED &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) ==
                    PackageManager.PERMISSION_GRANTED &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                    PackageManager.PERMISSION_GRANTED
        } else {
            // API <= 30: BLUETOOTH + ACCESS_FINE_LOCATION required for scanning
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH) ==
                    PackageManager.PERMISSION_GRANTED &&
                    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
        }
    }

    private fun handleScanResult(result: ScanResult) {
        val manufacturerData = result.scanRecord
            ?.getManufacturerSpecificData(SosPacket.MANUFACTURER_ID)
            ?: return

        val packet = SosPacket.decode(manufacturerData) ?: return

        // 1. Discard expired packets
        if (packet.isExpired()) {
            Log.d(TAG, "Dropped expired packet id=${packet.packetId}")
            return
        }

        // 2. Deduplicate by packet ID
        if (seenPacketIdSet.contains(packet.packetId)) {
            Log.d(TAG, "Dropped duplicate packet id=${packet.packetId}")
            return
        }

        // 3. Add to seen cache (FIFO eviction at 64 entries)
        if (seenPacketIds.size >= 64) {
            val evicted = seenPacketIds.removeFirst()
            seenPacketIdSet.remove(evicted)
        }
        seenPacketIds.addLast(packet.packetId)
        seenPacketIdSet.add(packet.packetId)

        Log.i(TAG, "Received SOS packet: $packet (RSSI: ${result.rssi} dBm)")

        // 4. Notify observers (ViewModel or ForegroundService) on main thread
        if (packet.isSosActive) {
            _incomingSosPackets.tryEmit(packet)
            scope.launch(Dispatchers.Main) {
                onSosPacketReceived?.invoke(packet)
            }
        }

        // 5. Log the hop event for UI
        val hopEvent = HopEvent(
            packetId = packet.packetId,
            hopCount = packet.hopCount,
            hasGps = packet.latitude != null
        )
        _hopLog.value = (listOf(hopEvent) + _hopLog.value).take(10) // keep last 10
        _totalHopsRelayed.value = _totalHopsRelayed.value + 1

        // 6. Relay if hop limit not exceeded
        if (packet.hopCount < SosPacket.MAX_HOPS) {
            val relayPacket = packet.withIncrementedHop()
            Log.i(TAG, "Relaying packet hop=${relayPacket.hopCount}")
            if (canAdvertise) {
                doAdvertise(relayPacket)
            } else {
                Log.d(TAG, "This device cannot advertise — relay skipped (scan-only mode)")
            }
        } else {
            Log.d(TAG, "Packet at MAX_HOPS (${SosPacket.MAX_HOPS}), not relaying further")
        }
    }

    private fun doAdvertise(packet: SosPacket) {
        val bleAdvertiser = bluetoothAdapter?.bluetoothLeAdvertiser
        if (bleAdvertiser == null) {
            setError("BLE Advertiser hardware unavailable on this device.")
            return
        }

        val encodedPayload = packet.encode()
        if (encodedPayload.size > SosPacket.MAX_MANUFACTURER_PAYLOAD_SIZE) {
            setError("SOS packet (${encodedPayload.size} B) exceeds BLE legacy limit (${SosPacket.MAX_MANUFACTURER_PAYLOAD_SIZE} B).")
            Log.e(TAG, "Encoded payload size ${encodedPayload.size}B > max ${SosPacket.MAX_MANUFACTURER_PAYLOAD_SIZE}B")
            return
        }

        val cb = advertiseCallback
        if (cb != null) {
            try {
                bleAdvertiser.stopAdvertising(cb)
            } catch (e: Exception) {
                Log.w(TAG, "Could not stop previous advertise: ${e.message}")
            }
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)  // beacon-only, no GATT
            .setTimeout(0)          // advertise indefinitely
            .build()

        val data = AdvertiseData.Builder()
            .addManufacturerData(SosPacket.MANUFACTURER_ID, encodedPayload)
            .setIncludeDeviceName(false)  // privacy: do not broadcast device name
            .setIncludeTxPowerLevel(false)
            .build()

        val newCb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                Log.i(TAG, "BLE advertise started — packet hop=${packet.hopCount}, size=${encodedPayload.size}B")
                _isAdvertising.value = true
                _errorMessage.value = null
                updateCompositeState()
            }

            override fun onStartFailure(errorCode: Int) {
                Log.w(TAG, "BLE advertise failed: $errorCode")
                if (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE && packet.latitude != null) {
                    // Fall back to compact base packet without GPS if GPS pushed it over adapter limit
                    Log.w(TAG, "Packet with GPS exceeded adapter limit. Retrying with compact base packet.")
                    val fallbackPacket = packet.copy(latitude = null, longitude = null)
                    doAdvertise(fallbackPacket)
                    return
                }

                val msg = when (errorCode) {
                    ADVERTISE_FAILED_DATA_TOO_LARGE -> "SOS packet (${encodedPayload.size} B) too large for BLE adapter legacy frame."
                    ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "Too many active advertisers. Stop other BLE apps."
                    ADVERTISE_FAILED_ALREADY_STARTED -> "Advertisement already active."
                    ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "BLE advertising not supported on this device."
                    ADVERTISE_FAILED_INTERNAL_ERROR -> "BLE internal error. Try toggling Bluetooth."
                    else -> "BLE advertise failed (code $errorCode)."
                }
                setError(msg)
                _isAdvertising.value = false
                updateCompositeState()
            }
        }

        try {
            bleAdvertiser.startAdvertising(settings, data, newCb)
            advertiser = bleAdvertiser
            advertiseCallback = newCb
        } catch (e: SecurityException) {
            setError("Bluetooth advertising permission denied.")
            Log.w(TAG, "SecurityException advertising: ${e.message}")
        } catch (e: Exception) {
            setError("Failed to start BLE advertising: ${e.message}")
            Log.e(TAG, "Exception advertising", e)
        }
    }

    private fun updateCompositeState() {
        _bleRelayState.value = when {
            _isScanning.value && _isAdvertising.value -> BleRelayState.RELAY_ACTIVE
            _isAdvertising.value -> BleRelayState.ADVERTISING
            _isScanning.value -> BleRelayState.SCANNING
            else -> BleRelayState.OFF
        }
    }

    private fun setError(message: String) {
        _errorMessage.value = message
        _bleRelayState.value = BleRelayState.ERROR
        Log.w(TAG, "BleRelayManager error: $message")
    }
}
