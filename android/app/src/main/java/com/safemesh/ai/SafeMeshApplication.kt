package com.safemesh.ai

import android.app.Application
import com.safemesh.ai.data.ble.BleRelayManager
import com.safemesh.ai.data.local.PreferencesManager
import com.safemesh.ai.data.location.LocationService
import com.safemesh.ai.data.repository.EmergencyRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class SafeMeshApplication : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var preferencesManager: PreferencesManager
        private set

    lateinit var locationService: LocationService
        private set

    lateinit var emergencyRepository: EmergencyRepository
        private set

    lateinit var bleRelayManager: BleRelayManager
        private set

    @Volatile
    var isUiActive: Boolean = false

    override fun onCreate() {
        super.onCreate()
        preferencesManager = PreferencesManager(this)
        locationService = LocationService(this)
        emergencyRepository = EmergencyRepository(preferencesManager, locationService)
        bleRelayManager = BleRelayManager(
            context = this,
            scope = appScope
        )
    }
}
