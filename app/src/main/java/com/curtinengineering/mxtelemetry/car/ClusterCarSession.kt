package com.curtinengineering.mxtelemetry.car

import android.content.Intent
import android.util.Log
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.curtinengineering.mxtelemetry.Mode
import com.curtinengineering.mxtelemetry.ObdBluetoothService
import com.curtinengineering.mxtelemetry.TelemetryHub

/**
 * Android Auto session lifecycle manager creating the main projection screen
 * and cleanly flushing logs and stopping OBD connection when session ends.
 */
class ClusterCarSession : Session(), DefaultLifecycleObserver {

    init {
        lifecycle.addObserver(this)
    }

    override fun onCreateScreen(intent: Intent): Screen {
        return ClusterScreen(carContext)
    }

    override fun onDestroy(owner: LifecycleOwner) {
        super.onDestroy(owner)
        Log.d("OBD_RAW", "Android Auto session destroyed. Stopping OBD service and flushing logs...")
        if (TelemetryHub.mode.value == Mode.BLUETOOTH) {
            ObdBluetoothService.send(carContext, ObdBluetoothService.ACTION_STOP)
        }
    }
}
