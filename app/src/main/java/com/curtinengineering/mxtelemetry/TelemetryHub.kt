package com.curtinengineering.mxtelemetry

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalTime
import java.time.format.DateTimeFormatter

enum class Mode { IDLE, DEMO, BLUETOOTH }

enum class DriverRatingTier(
    val letter: String,
    val colorHex: String,
    val colorInt: Int
) {
    S("S", "#00E5FF", 0xFF00E5FF.toInt()), // Cyan
    A("A", "#00E676", 0xFF00E676.toInt()), // Green
    B("B", "#FFFFFF", 0xFFFFFFFF.toInt()), // White
    C("C", "#FFB300", 0xFFFFB300.toInt()), // Amber
    D("D", "#FF6D00", 0xFFFF6D00.toInt()), // Orange
    E("E", "#D31120", 0xFFD31120.toInt()); // Red

    companion object {
        fun fromPoints(points: Float): DriverRatingTier {
            return when {
                points >= 92.0f -> S
                points >= 82.0f -> A
                points >= 70.0f -> B
                points >= 55.0f -> C
                points >= 35.0f -> D
                else -> E
            }
        }
    }
}

enum class PerfTimerState { IDLE, ARMED, TIMING, COMPLETE }

/**
 * App-wide state the service writes and the UI reads.
 */
object TelemetryHub {
    val telemetry = MutableStateFlow<TelemetryData?>(null)
    val mode = MutableStateFlow(Mode.IDLE)
    val status = MutableStateFlow("Idle")
    val supportedPids = MutableStateFlow<Set<Int>>(emptySet())
    val pollHz = MutableStateFlow(0f)
    val logging = MutableStateFlow(false)
    val logPath = MutableStateFlow<String?>(null)

    val trackMode = MutableStateFlow(false)
    val tpmsData = MutableStateFlow(TpmsData())

    val perfTimerState = MutableStateFlow(PerfTimerState.IDLE)
    val time0to30 = MutableStateFlow<Float?>(null)
    val time0to60 = MutableStateFlow<Float?>(null)
    val timeEighthMile = MutableStateFlow<Float?>(null)

    val tripMiles = MutableStateFlow(0f)
    val lifetimeMiles = MutableStateFlow(0f)
    val currentDriveScore = MutableStateFlow(75f)
    val overallScore = MutableStateFlow(75f)

    val currentRatingTier = MutableStateFlow(DriverRatingTier.B)
    val overallRatingTier = MutableStateFlow(DriverRatingTier.B)

    val sessionPeakLatG = MutableStateFlow(0f)
    val sessionPeakRpm = MutableStateFlow(0f)

    @Volatile var latestSensorLatG: Float = 0f
    @Volatile var latestSensorLongG: Float = 0f
    @Volatile var latGOffset: Float = 0f
    @Volatile var longGOffset: Float = 0f

    private const val MAX_RAW_LINES = 400
    private val _raw = MutableStateFlow<List<String>>(emptyList())
    val raw: StateFlow<List<String>> = _raw
    private val stamp = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    fun log(line: String) {
        val l = LocalTime.now().format(stamp) + "  " + line
        _raw.update { (it + l).takeLast(MAX_RAW_LINES) }
    }

    fun clearRaw() { _raw.value = emptyList() }
}
