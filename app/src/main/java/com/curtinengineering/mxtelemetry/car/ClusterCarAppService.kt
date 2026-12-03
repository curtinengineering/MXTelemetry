package com.curtinengineering.mxtelemetry.car

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.car.app.CarAppService
import androidx.car.app.Session
import androidx.car.app.validation.HostValidator
import androidx.core.content.ContextCompat
import com.curtinengineering.mxtelemetry.Mode
import com.curtinengineering.mxtelemetry.ObdBluetoothService
import com.curtinengineering.mxtelemetry.TelemetryHub

/**
 * Automotive service entry point handling Android Auto connection lifecycles.
 */
class ClusterCarAppService : CarAppService() {

    override fun createHostValidator(): HostValidator {
        return HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
    }

    override fun onCreateSession(): Session {
        triggerAutoConnect(this)
        return ClusterCarSession()
    }

    companion object {
        fun triggerAutoConnect(context: Context) {
            try {
                if (TelemetryHub.mode.value != Mode.IDLE) return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                        Log.w("OBD_RAW", "BLUETOOTH_CONNECT permission not granted for Android Auto auto-connect")
                        return
                    }
                }
                val prefs = context.getSharedPreferences("mxtelemetry_prefs", Context.MODE_PRIVATE)
                val lastMac = prefs.getString("last_mac", null)
                if (!lastMac.isNullOrBlank()) {
                    Log.d("OBD_RAW", "Android Auto session created. Auto-starting OBD connection to $lastMac...")
                    ObdBluetoothService.send(context, ObdBluetoothService.ACTION_START_BT, lastMac)
                }
            } catch (e: Exception) {
                Log.e("OBD_RAW", "Error triggering auto-connect from Android Auto session: ${e.message}", e)
            }
        }
    }
}
