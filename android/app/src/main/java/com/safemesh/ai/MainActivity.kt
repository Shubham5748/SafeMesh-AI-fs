package com.safemesh.ai

import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import com.safemesh.ai.service.SafeMeshForegroundService
import com.safemesh.ai.ui.navigation.MainAppNavigation
import com.safemesh.ai.ui.theme.SafeMeshAITheme
import com.safemesh.ai.ui.viewmodel.EmergencyViewModel
import com.safemesh.ai.ui.viewmodel.EmergencyViewModelFactory

class MainActivity : ComponentActivity() {

    private val viewModel: EmergencyViewModel by viewModels {
        val app = application as SafeMeshApplication
        EmergencyViewModelFactory(app, app.emergencyRepository)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SafeMeshAITheme {
                MainAppNavigation(viewModel = viewModel)
            }
        }
        // Start background protection service — wrapped in try-catch so a
        // service failure never prevents the app from opening.
        try {
            SafeMeshForegroundService.start(this)
        } catch (e: Exception) {
            Log.e("MainActivity", "Could not start foreground service: ${e.message}")
        }
    }

    override fun onStart() {
        super.onStart()
        (application as SafeMeshApplication).isUiActive = true
    }

    override fun onStop() {
        super.onStop()
        (application as SafeMeshApplication).isUiActive = false
    }
}
