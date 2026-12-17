package com.curtinengineering.mxtelemetry.car

import android.content.Intent
import android.util.Log
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

/**
 * Android Auto session lifecycle manager creating the main projection screen.
 * The telemetry logging lifecycle is decoupled from Android Auto projection sessions,
 * allowing background OBD-II logging to continue uninterrupted.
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
        Log.d("OBD_RAW", "Android Auto projection surface detached. Telemetry service remains active in background.")
    }
}
