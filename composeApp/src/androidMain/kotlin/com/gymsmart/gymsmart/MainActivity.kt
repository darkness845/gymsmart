package com.gymsmart.gymsmart

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.remember
import androidx.core.content.ContextCompat
import androidx.health.connect.client.HealthConnectClient
import com.gymsmart.gymsmart.services.HealthConnectProvider
import com.gymsmart.gymsmart.services.HealthSyncReminder
import com.gymsmart.gymsmart.services.LocationService
import com.gymsmart.gymsmart.services.appContext
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.StepsRecord
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord

class MainActivity : ComponentActivity() {

    private val healthPermissions = setOf(
        HealthPermission.getReadPermission(StepsRecord::class),
        HealthPermission.getReadPermission(ActiveCaloriesBurnedRecord::class)
    )

    private val requestHealthPermissions = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { granted ->
        println("Resultado permisos Health Connect: $granted")
    }

    // El aviso de las 22:30 (HealthSyncReminder) es independiente de que se abra alguna vez una
    // sesión de entreno, que es donde ya se pedía este permiso para el aviso de fin de descanso. Se
    // pide también aquí para que llegue aunque el usuario solo use Nutrición.
    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        println("Resultado permiso de notificaciones: $granted")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        appContext = applicationContext

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        // Se reprograma en cada arranque de la app, no solo una vez: así, si el usuario nunca
        // reinicia el telefono, el aviso igualmente se mantiene en pie sin depender del receptor de
        // arranque (ver HealthSyncReminderReceiver). Reprogramar un aviso ya programado es inofensivo.
        HealthSyncReminder.scheduleNext(this)

        val healthProvider = HealthConnectProvider(this)

        lifecycleScope.launch {
            if (HealthConnectClient.getSdkStatus(this@MainActivity) == HealthConnectClient.SDK_AVAILABLE) {
                val client = HealthConnectClient.getOrCreate(this@MainActivity)
                val granted = client.permissionController.getGrantedPermissions()
                if (!granted.containsAll(healthPermissions)) {
                    requestHealthPermissions.launch(healthPermissions)
                }
            }
        }

        setContent {
            val locationService = remember { LocationService(this) }
            var pendingLocationCallback: ((Boolean) -> Unit)? = null
            var pendingCameraCallback: ((Boolean) -> Unit)? = null

            val locationPermLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted ->
                pendingLocationCallback?.invoke(granted)
                pendingLocationCallback = null
            }

            val cameraPermLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted ->
                pendingCameraCallback?.invoke(granted)
                pendingCameraCallback = null
            }

            App(
                locationProvider = locationService,
                healthDataProvider = healthProvider,
                onRequestLocationPermission = { callback ->
                    pendingLocationCallback = callback
                    locationPermLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                },
                onRequestCameraPermission = { callback ->
                    pendingCameraCallback = callback
                    cameraPermLauncher.launch(Manifest.permission.CAMERA)
                }
            )
        }
    }
}