package com.curtinengineering.mxtelemetry

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * BroadcastReceiver listening for Bluetooth ACL connection events to automatically start OBD telemetry logging
 * as soon as the phone connects to the car's head unit, and stop/flush logging when the ignition turns off.
 */
class CarBluetoothReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

        val deviceName = try { device?.name ?: "" } catch (_: Exception) { "" }
        val deviceAddress = try { device?.address ?: "" } catch (_: Exception) { "" }

        val prefs = context.getSharedPreferences("mxtelemetry_prefs", Context.MODE_PRIVATE)
        val savedHeadUnitMac = prefs.getString("car_head_unit_mac", "") ?: ""
        val lastObdMac = prefs.getString("last_mac", "") ?: ""

        val isHeadUnitMatch = when {
            savedHeadUnitMac.isNotEmpty() -> deviceAddress.equals(savedHeadUnitMac, ignoreCase = true)
            else -> {
                val lowerName = deviceName.lowercase()
                lowerName.contains("mazda") || lowerName.contains("car") || lowerName.contains("my_car")
            }
        }

        if (action == BluetoothDevice.ACTION_ACL_CONNECTED) {
            Log.d("OBD_RAW", "Bluetooth ACL_CONNECTED: $deviceName ($deviceAddress)")
            if (isHeadUnitMatch && lastObdMac.isNotEmpty() && TelemetryHub.mode.value == Mode.IDLE) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                        Log.w("OBD_RAW", "BLUETOOTH_CONNECT permission not granted for CarBluetoothReceiver")
                        return
                    }
                }
                Log.d("OBD_RAW", "Car head unit connected. Auto-starting OBD service for $lastObdMac...")
                ObdBluetoothService.send(context, ObdBluetoothService.ACTION_START_BT, lastObdMac)
            }
        } else if (action == BluetoothDevice.ACTION_ACL_DISCONNECTED) {
            Log.d("OBD_RAW", "Bluetooth ACL_DISCONNECTED: $deviceName ($deviceAddress)")
            if (isHeadUnitMatch && TelemetryHub.mode.value == Mode.BLUETOOTH) {
                Log.d("OBD_RAW", "Car head unit disconnected. Stopping OBD service and flushing logs...")
                ObdBluetoothService.send(context, ObdBluetoothService.ACTION_STOP)
            }
        }
    }
}
