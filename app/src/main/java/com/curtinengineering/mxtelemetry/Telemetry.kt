package com.curtinengineering.mxtelemetry

import android.content.Context
import android.os.SystemClock
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.abs

data class PowerMetrics(val horsepower: Float, val torqueLbFt: Float)

data class TpmsData(
    val flPsi: Float? = null,
    val frPsi: Float? = null,
    val rlPsi: Float? = null,
    val rrPsi: Float? = null,
    val flTempC: Float? = null,
    val frTempC: Float? = null,
    val rlTempC: Float? = null,
    val rrTempC: Float? = null
) {
    val flTempF: Float? get() = flTempC?.let { it * 1.8f + 32f }
    val frTempF: Float? get() = frTempC?.let { it * 1.8f + 32f }
    val rlTempF: Float? get() = rlTempC?.let { it * 1.8f + 32f }
    val rrTempF: Float? get() = rrTempC?.let { it * 1.8f + 32f }
}

/**
 * Immutable snapshot of vehicle state for the current frame.
 */
data class TelemetryData(
    val timestampMs: Long,
    val rpm: Float,
    val speedKmh: Float,
    val throttlePlatePct: Float? = null,
    val pedalPct: Float? = null,
    val pedalDPct: Float? = null,
    val pedalEPct: Float? = null,
    val engineLoadPct: Float? = null,
    val mafGs: Float? = null,
    val coolantTempC: Float? = null,
    val intakeTempC: Float? = null,
    val oilTempC: Float? = null,
    val calculatedGear: String = "N",
    val clutchPedalPct: Float = 0f,
    val estimatedBrakePct: Float = 0f,
    val targetDownshiftRpm: Float? = null,
    val revMatchDeltaRpm: Float? = null,
    val lateralG: Float = 0f,
    val longitudinalG: Float = 0f,
    val instantMpg: Float = 0f,
    val fuelRateGph: Float = 0f,
    val horsepower: Float = 0f,
    val torqueLbFt: Float = 0f,
    val tripMiles: Float = 0f,
    val driveScore: Float = 75f,
    val tpms: TpmsData = TpmsData(),
    val gpsLat: Double? = null,
    val gpsLong: Double? = null,
    val gpsSpeedMph: Float? = null,
    val gpsHeading: Float? = null,
    val suggestedGear: String? = null,
    val revMatchStatus: String = "",
    val isStallWarning: Boolean = false,
    val revMatchTargetGear: Int? = null,
    val isDecoupled: Boolean = false,
    val source: String = "obd"
) {
    val speedMph: Float get() = speedKmh / 1.609344f
    val coolantTempF: Float get() = (coolantTempC ?: 20f) * 1.8f + 32f
    val intakeTempF: Float get() = (intakeTempC ?: 20f) * 1.8f + 32f
    val oilTempF: Float get() = (oilTempC ?: 20f) * 1.8f + 32f
    val driveRatingLetter: String get() = DriverRatingTier.fromPoints(driveScore).letter
    val dynamicRedlineRpm: Float get() {
        val ect = coolantTempC ?: 90f
        return when {
            ect < 60f -> 6000f
            ect < 70f -> 6800f
            else -> 7200f
        }
    }
    val isRevMatchReady: Boolean get() = revMatchStatus == "1" || (revMatchDeltaRpm?.let { abs(it) < VehicleConstants.REV_MATCH_TOLERANCE_RPM } ?: false)
    val isOverRevRisk: Boolean get() = targetDownshiftRpm?.let { it > dynamicRedlineRpm } ?: false

    // Universal dynamic brake percentage (0..100%)
    val dynamicBrakePct: Float
        get() {
            if (estimatedBrakePct > 0f) return estimatedBrakePct
            val ped = pedalPct ?: 0f
            return if (ped <= 1.0f && longitudinalG < -0.15f) {
                (abs(longitudinalG) * 100f).coerceIn(0f, 100f)
            } else {
                0f
            }
        }

    // Universal dynamic clutch percentage (0..100%)
    val dynamicClutchPct: Float
        get() = if (isDecoupled || clutchPedalPct > 50f) 100f else 0f
}

/**
 * Parses raw OBD-II CAN bus hexadecimal responses for speed, RPM, throttle, engine load,
 * coolant, intake, MAF, and pedal position into structured data classes.
 */
object ObdParser {
    const val PID_ENGINE_LOAD = 0x04
    const val PID_COOLANT_TEMP = 0x05
    const val PID_RPM = 0x0C
    const val PID_SPEED = 0x0D
    const val PID_INTAKE_TEMP = 0x0F
    const val PID_MAF = 0x10
    const val PID_THROTTLE = 0x11
    const val PID_PEDAL_5A = 0x5A

    private val BYTES_PER_PID = mapOf(
        PID_ENGINE_LOAD to 1,
        PID_COOLANT_TEMP to 1,
        PID_RPM to 2,
        PID_SPEED to 1,
        PID_INTAKE_TEMP to 1,
        PID_MAF to 2,
        PID_THROTTLE to 1,
        PID_PEDAL_5A to 1
    )

    private var prevSpeedMph = 0f
    private var lastSpeedKmh = 0f
    private var lastTimestampMs = 0L
    private var hadPriorBraking = false
    private var smoothedBrakePct = 0.0f

    val gearTracker = GearTracker()
    val stallDetector = StallDetector()
    val revMatchTracker = RevMatchTracker()

    fun calculatePowerMetrics(rpm: Float, mafGs: Float?, pedalPct: Float): PowerMetrics {
        val maf = mafGs ?: 0f
        if (rpm < 500f || maf < 0.5f || pedalPct < 1.0f) {
            return PowerMetrics(0f, 0f)
        }
        val rawHp = maf / 0.80f
        val clampedHp = rawHp.coerceIn(0f, 200f)
        val rawTorque = if (rpm > 0f) (clampedHp * 5252f) / rpm else 0f
        val clampedTorque = rawTorque.coerceIn(0f, 175f)
        return PowerMetrics(clampedHp, clampedTorque)
    }

    /**
     * Exponential Moving Average (EMA) low-pass filter to smooth estimated brake signal.
     */
    fun filterBrake(targetBrakePct: Float): Float {
        val alpha = if (targetBrakePct > smoothedBrakePct) 0.35f else 0.20f
        smoothedBrakePct += alpha * (targetBrakePct - smoothedBrakePct)
        if (smoothedBrakePct < 1.0f && targetBrakePct == 0.0f) {
            smoothedBrakePct = 0.0f
        }
        return smoothedBrakePct.coerceIn(0.0f, 100.0f)
    }

    fun resetTrackers() {
        prevSpeedMph = 0f
        lastSpeedKmh = 0f
        lastTimestampMs = 0L
        hadPriorBraking = false
        smoothedBrakePct = 0.0f
        gearTracker.reset()
        stallDetector.reset()
        revMatchTracker.reset()
    }

    fun parseResponse(raw: String): Map<Int, List<Int>> {
        var clean = raw.replace("\r", "").replace("\n", "").replace(" ", "").uppercase(Locale.US)

        // Sanitize multi-frame ISO-TP CAN headers (e.g. 00A0:410C0C6E0D001:11210F41000000 -> 410C0C6E0D0011210F41000000)
        clean = clean.replace(Regex("^[0-9A-FA-F]{3}:?"), "")
        clean = clean.replace(Regex("[0-9A-FA-F]:"), "")

        val idx = clean.indexOf("41")
        if (idx == -1) return emptyMap()

        val bytes = mutableListOf<Int>()
        var i = idx + 2
        while (i + 1 < clean.length) {
            val b = try {
                clean.substring(i, i + 2).toInt(16)
            } catch (_: NumberFormatException) {
                break
            }
            bytes.add(b)
            i += 2
        }

        val out = mutableMapOf<Int, List<Int>>()
        i = 0
        while (i < bytes.size) {
            val pid = bytes[i]
            val n = BYTES_PER_PID[pid] ?: break
            if (i + 1 + n > bytes.size) break
            out.putIfAbsent(pid, bytes.subList(i + 1, i + 1 + n))
            i += 1 + n
        }
        return out
    }

    /**
     * Parses Mazda Mode 22 TPMS response bytes (0x2A05..0x2A08 PSI, 0x2A0A..0x2A0D °C).
     */
    fun parseTpmsResponse(raw: String): TpmsData {
        val clean = raw.replace("\r", "").replace("\n", "").replace(" ", "").uppercase(Locale.US)
        val idx = clean.indexOf("62") // Mode 22 response header 62
        if (idx == -1) return TpmsData()

        val bytes = mutableListOf<Int>()
        var i = idx + 2
        while (i + 1 < clean.length) {
            val b = try {
                clean.substring(i, i + 2).toInt(16)
            } catch (_: NumberFormatException) {
                break
            }
            bytes.add(b)
            i += 2
        }

        var flPsi: Float? = null
        var frPsi: Float? = null
        var rlPsi: Float? = null
        var rrPsi: Float? = null
        var flTemp: Float? = null
        var frTemp: Float? = null
        var rlTemp: Float? = null
        var rrTemp: Float? = null

        i = 0
        while (i + 3 < bytes.size) {
            val pid = (bytes[i] shl 8) or bytes[i + 1]
            val val16 = (bytes[i + 2] shl 8) or bytes[i + 3]
            val val8 = bytes[i + 3]
            when (pid) {
                0x2A05, 0xC901 -> flPsi = val16 * 0.0145f
                0x2A06, 0xC902 -> frPsi = val16 * 0.0145f
                0x2A07, 0xC903 -> rlPsi = val16 * 0.0145f
                0x2A08, 0xC904 -> rrPsi = val16 * 0.0145f
                0x2A0A -> flTemp = (val8 - 40).toFloat()
                0x2A0B -> frTemp = (val8 - 40).toFloat()
                0x2A0C -> rlTemp = (val8 - 40).toFloat()
                0x2A0D -> rrTemp = (val8 - 40).toFloat()
            }
            i += 4
        }

        return TpmsData(
            flPsi = flPsi?.coerceIn(10f, 60f),
            frPsi = frPsi?.coerceIn(10f, 60f),
            rlPsi = rlPsi?.coerceIn(10f, 60f),
            rrPsi = rrPsi?.coerceIn(10f, 60f),
            flTempC = flTemp?.coerceIn(-20f, 120f),
            frTempC = frTemp?.coerceIn(-20f, 120f),
            rlTempC = rlTemp?.coerceIn(-20f, 120f),
            rrTempC = rrTemp?.coerceIn(-20f, 120f)
        )
    }

    /** Single ingestion entry point for live, demo, and replay telemetry samples. */
    fun onSample(sample: TelemetryData, nowMs: Long = sample.timestampMs): TelemetryData {
        val rpm = sample.rpm
        val speedMph = sample.speedMph
        val pedalPct = sample.pedalPct ?: sample.throttlePlatePct ?: 0f

        val displayGearInt = gearTracker.update(nowMs, rpm, speedMph, pedalPct)
        val calcGearStr = displayGearInt?.toString() ?: "N"

        // Virtual Clutch: 100% when rolling in neutral or revving >= 1200 RPM while stopped.
        // When stopped (speedMph <= 1.0) and rpm < 1200, allow clutch state to stay 0%.
        val isDecoupled = when {
            speedMph > 1.0f -> displayGearInt == null
            else -> displayGearInt == null && rpm >= 1200f
        }

        val isStallAlert = stallDetector.update(rpm, speedMph, pedalPct, displayGearInt)

        val revTarget = revMatchTracker.update(nowMs, speedMph, isDecoupled, gearTracker.lastLockedGear)
        val targetDownshiftRpm = revTarget?.targetRpm
        val revMatchDeltaRpm = targetDownshiftRpm?.let { rpm - targetDownshiftRpm }
        val revMatchStatusStr = if (targetDownshiftRpm != null) {
            if (abs(rpm - targetDownshiftRpm) <= VehicleConstants.REV_MATCH_TOLERANCE_RPM) "1" else "0"
        } else ""

        return sample.copy(
            calculatedGear = calcGearStr,
            isDecoupled = isDecoupled,
            clutchPedalPct = if (isDecoupled) 100f else 0f,
            isStallWarning = isStallAlert,
            targetDownshiftRpm = targetDownshiftRpm,
            revMatchDeltaRpm = revMatchDeltaRpm,
            revMatchTargetGear = revTarget?.gear,
            revMatchStatus = revMatchStatusStr,
            tripMiles = TelemetryHub.tripMiles.value,
            driveScore = TelemetryHub.currentDriveScore.value,
            tpms = TelemetryHub.tpmsData.value
        )
    }

    fun processValues(
        values: Map<Int, List<Int>>,
        sensorLatG: Float = 0f,
        sensorLongG: Float = 0f,
        nowMs: Long = try { SystemClock.elapsedRealtime() } catch (_: Exception) { System.currentTimeMillis() }
    ): TelemetryData {

        val rpm = values[PID_RPM]?.let { if (it.size >= 2) (it[0] * 256 + it[1]) / 4f else null } ?: 0f
        val speedKmh = values[PID_SPEED]?.getOrNull(0)?.toFloat() ?: 0f
        val speedMph = speedKmh / 1.609344f

        val throttlePlate = values[PID_THROTTLE]?.getOrNull(0)?.let { it * 100f / 255f }
        val pedal5A = values[PID_PEDAL_5A]?.getOrNull(0)?.let { it * 100f / 255f }

        // Calibrate drive-by-wire ghost throttle offset: 12.0% is idle rest position, 85.0% is wide-open throttle limit
        val computedPedal = throttlePlate?.let {
            ((it - 12.0f) / (85.0f - 12.0f) * 100f).coerceIn(0.0f, 100.0f)
        }
        val pedalPctVal = pedal5A ?: computedPedal ?: 0f

        val dtSec = if (lastTimestampMs > 0L && nowMs > lastTimestampMs) {
            (nowMs - lastTimestampMs) / 1000f
        } else 0.05f

        // Decel Brake Estimation
        val decelG = if (dtSec > 0f) -((speedMph - prevSpeedMph) * 0.44704f) / (dtSec * 9.80665f) else 0f
        val calcLongG = if (abs(sensorLongG) > 0.02f) sensorLongG else -decelG.coerceIn(-1.2f, 1.2f)

        prevSpeedMph = speedMph
        lastSpeedKmh = speedKmh
        lastTimestampMs = nowMs

        // Gate G-forces when stationary (speedMph <= 0.5f) to eliminate false handling spikes while parked
        val (activeLatG, activeLongG) = if (speedMph <= 0.5f) {
            if (abs(sensorLatG) > 0.01f) TelemetryHub.latGOffset += sensorLatG * 0.05f
            if (abs(sensorLongG) > 0.01f) TelemetryHub.longGOffset += sensorLongG * 0.05f
            0f to 0f
        } else {
            sensorLatG to calcLongG
        }

        val maf = values[PID_MAF]?.let { if (it.size >= 2) (it[0] * 256 + it[1]) / 100f else null }
        val powerMetrics = calculatePowerMetrics(rpm, maf, pedalPctVal)

        val instantMpg = if (maf != null && maf > 0.1f && speedMph > 2f) {
            ((speedMph * 7.107f) / maf).coerceIn(0f, 99.9f)
        } else {
            0f
        }

        val fuelGph = if (maf != null) (maf / 3.027f).coerceIn(0.1f, 50f) else 0f

        // Raw brake target determination
        val rawTargetBrake = if (speedMph > 0.5f && activeLongG < -0.15f && pedalPctVal <= 1.0f) {
            hadPriorBraking = true
            (abs(activeLongG) * 100f).coerceIn(0f, 100f)
        } else if (speedMph <= 1.0f && hadPriorBraking && pedalPctVal <= 1.0f) {
            25f // Brake hold at red light
        } else {
            if (speedMph > 1.0f || pedalPctVal > 1.0f) {
                hadPriorBraking = false
            }
            0f
        }

        // EMA Low-Pass Filtered Brake Percentage
        val estimatedBrake = filterBrake(rawTargetBrake)

        val rawSample = TelemetryData(
            timestampMs = System.currentTimeMillis(),
            rpm = rpm,
            speedKmh = speedKmh,
            throttlePlatePct = throttlePlate,
            pedalPct = pedalPctVal,
            pedalDPct = pedal5A,
            pedalEPct = null,
            engineLoadPct = values[PID_ENGINE_LOAD]?.getOrNull(0)?.let { it * 100f / 255f },
            mafGs = maf,
            coolantTempC = values[PID_COOLANT_TEMP]?.getOrNull(0)?.let { (it - 40).toFloat() },
            intakeTempC = values[PID_INTAKE_TEMP]?.getOrNull(0)?.let { (it - 40).toFloat() },
            oilTempC = null,
            estimatedBrakePct = estimatedBrake,
            lateralG = activeLatG,
            longitudinalG = activeLongG,
            instantMpg = instantMpg,
            fuelRateGph = fuelGph,
            horsepower = powerMetrics.horsepower,
            torqueLbFt = powerMetrics.torqueLbFt,
            tripMiles = TelemetryHub.tripMiles.value,
            driveScore = TelemetryHub.currentDriveScore.value,
            tpms = TelemetryHub.tpmsData.value,
            source = "obd"
        )

        return onSample(rawSample, nowMs)
    }
}

/**
 * Manages raw OBD-II socket communication commands and init sequences for ELM327 / vLinker adapters.
 */
class ObdCommander(private val input: InputStream, private val output: OutputStream) {

    fun send(cmd: String): String {
        output.write("$cmd\r".toByteArray(StandardCharsets.US_ASCII))
        output.flush()

        val sb = StringBuilder()
        val buf = ByteArray(256)
        val start = System.currentTimeMillis()

        while (System.currentTimeMillis() - start < 1500) {
            if (input.available() > 0) {
                val n = input.read(buf)
                if (n > 0) {
                    val s = String(buf, 0, n, StandardCharsets.US_ASCII)
                    sb.append(s)
                    if (s.contains(">")) break
                }
            } else {
                SystemClock.sleep(10)
            }
        }
        return sb.toString()
    }

    fun initAdapter() {
        send("AT Z")
        send("AT E0")
        send("AT L0")
        send("AT S0")
        send("AT SP 6") // ISO 15765-4 CAN (11 bit ID, 500 kbaud)
    }

    fun discoverPids(): Set<Int> {
        val res = send("01 00")
        val parsed = ObdParser.parseResponse(res)
        val bytes = parsed[0] ?: return emptySet()
        val pids = mutableSetOf<Int>()

        var bitIndex = 0
        for (b in bytes) {
            for (bit in 7 downTo 0) {
                bitIndex++
                if ((b and (1 shl bit)) != 0) {
                    pids.add(bitIndex)
                }
            }
        }
        return pids
    }
}

class PerformanceTimerTracker {
    var state = PerfTimerState.IDLE; private set
    var armedTimeMs = 0L; private set
    var startTimeMs = 0L; private set

    var time0to30Sec: Float? = null; private set
    var time0to60Sec: Float? = null; private set
    var timeEighthMileSec: Float? = null; private set

    private var accumulatedDistanceFeet = 0f
    private var lastTimeMs = 0L

    fun reset() {
        state = PerfTimerState.IDLE
        armedTimeMs = 0L
        startTimeMs = 0L
        time0to30Sec = null
        time0to60Sec = null
        timeEighthMileSec = null
        accumulatedDistanceFeet = 0f
        lastTimeMs = 0L
    }

    fun update(t: TelemetryData) {
        val nowMs = t.timestampMs
        val speedMph = t.speedMph

        when (state) {
            PerfTimerState.IDLE -> {
                if (speedMph < 0.5f) {
                    if (armedTimeMs == 0L) armedTimeMs = nowMs
                    else if (nowMs - armedTimeMs >= 1500L) {
                        state = PerfTimerState.ARMED
                        accumulatedDistanceFeet = 0f
                    }
                } else {
                    armedTimeMs = 0L
                }
            }

            PerfTimerState.ARMED -> {
                if (speedMph > 0.5f || t.longitudinalG > 0.15f) {
                    state = PerfTimerState.TIMING
                    startTimeMs = nowMs
                    lastTimeMs = nowMs
                    accumulatedDistanceFeet = 0f
                    time0to30Sec = null
                    time0to60Sec = null
                    timeEighthMileSec = null
                }
            }

            PerfTimerState.TIMING -> {
                if (lastTimeMs > 0L && nowMs > lastTimeMs) {
                    val dtSec = (nowMs - startTimeMs) / 1000f
                    val stepDt = (nowMs - lastTimeMs) / 1000f

                    val stepDistFeet = (speedMph * 1.46667f) * stepDt
                    accumulatedDistanceFeet += stepDistFeet

                    if (speedMph >= 30f && time0to30Sec == null) {
                        time0to30Sec = dtSec
                    }
                    if (speedMph >= 60f && time0to60Sec == null) {
                        time0to60Sec = dtSec
                    }
                    if (accumulatedDistanceFeet >= 660f && timeEighthMileSec == null) {
                        timeEighthMileSec = dtSec
                    }

                    if (time0to60Sec != null && timeEighthMileSec != null) {
                        state = PerfTimerState.COMPLETE
                    }
                }
                lastTimeMs = nowMs
            }

            PerfTimerState.COMPLETE -> {
                if (speedMph < 0.5f) {
                    reset()
                }
            }
        }

        TelemetryHub.perfTimerState.value = state
        TelemetryHub.time0to30.value = time0to30Sec
        TelemetryHub.time0to60.value = time0to60Sec
        TelemetryHub.timeEighthMile.value = timeEighthMileSec
    }
}

class DriveScoreAndTripTracker(context: Context) {
    private val repo = UserPreferencesRepository(context)
    private var initialProfile = repo.loadProfile()

    var currentTripMiles: Float = 0f
        private set
    var lifetimeMiles: Float = initialProfile.lifetimeMiles
        private set
    var currentDriveScore: Float = initialProfile.driverRatingScore
        private set
    var overallScore: Float = initialProfile.overallScore
        private set

    private var lastTimestampMs = 0L
    private var lastPedalPct = 0f
    private var lastColdAbuseMs = 0L
    private var lastThrottleSpikeMs = 0L
    private var lastWarmRewardMs = 0L

    private var wasDecoupled = false
    private var lastShiftTargetRpm: Float? = null

    fun resetTrip() {
        currentTripMiles = 0f
        currentDriveScore = 75.0f
        wasDecoupled = false
        lastShiftTargetRpm = null
        TelemetryHub.tripMiles.value = 0f
        TelemetryHub.currentDriveScore.value = 75.0f
        TelemetryHub.currentRatingTier.value = DriverRatingTier.fromPoints(75.0f)
    }

    fun resetLifetimeOdo() {
        lifetimeMiles = 0f
        repo.saveProfile(UserProfile(lifetimeMiles = 0f, driverRatingScore = currentDriveScore, overallScore = overallScore))
        TelemetryHub.lifetimeMiles.value = 0f
    }

    fun update(t: TelemetryData) {
        val nowMs = t.timestampMs
        val isCurrentlyDecoupled = t.isDecoupled || t.clutchPedalPct > 50f

        if (lastTimestampMs > 0L && nowMs > lastTimestampMs) {
            val dtSec = (nowMs - lastTimestampMs) / 1000f
            if (dtSec in 0.001f..2.0f) {
                val dMiles = t.speedMph * (dtSec / 3600f)
                currentTripMiles += dMiles
                lifetimeMiles += dMiles

                // 1. Throttle & Clutch Smoothness: Suppress throttle-spike penalty if in Track Mode, clutch in, or decoupled
                val isTrackMode = TelemetryHub.trackMode.value
                val pedalPct = t.pedalPct ?: 0f
                val pedalDelta = abs(pedalPct - lastPedalPct)
                if (!isTrackMode && !isCurrentlyDecoupled && pedalDelta > 45f && dtSec < 0.15f && nowMs - lastThrottleSpikeMs > 3000L) {
                    if (t.rpm < 1500f && t.speedMph > 15f) {
                        currentDriveScore = (currentDriveScore - 1.0f).coerceIn(0f, 100f)
                        lastThrottleSpikeMs = nowMs
                    }
                }

                // 2. Mechanical Kindness (Warmup Protection)
                val ectC = t.coolantTempC
                if (ectC != null && ectC > 0f) {
                    if (ectC < 65f && t.rpm > 4000f && nowMs - lastColdAbuseMs > 5000L) {
                        currentDriveScore = (currentDriveScore - 4.0f).coerceIn(0f, 100f)
                        lastColdAbuseMs = nowMs
                    } else if (ectC >= 75f && nowMs - lastWarmRewardMs > 60000L) {
                        currentDriveScore = (currentDriveScore + 0.2f).coerceIn(0f, 100f)
                        lastWarmRewardMs = nowMs
                    }
                }

                // 3. Clutch-Release Rev-Match Shift Evaluation (Evaluated ONCE upon clutch release re-engaging gear > 1800 RPM)
                if (isCurrentlyDecoupled) {
                    wasDecoupled = true
                    if (t.targetDownshiftRpm != null) {
                        lastShiftTargetRpm = t.targetDownshiftRpm
                    }
                } else if (wasDecoupled) {
                    wasDecoupled = false
                    val targetRpm = lastShiftTargetRpm
                    if (targetRpm != null && t.rpm >= 1800f && t.calculatedGear != "N") {
                        val deltaRpm = abs(t.rpm - targetRpm)
                        if (deltaRpm <= 250f) {
                            currentDriveScore = (currentDriveScore + 1.5f).coerceIn(0f, 100f)
                        } else if (deltaRpm <= 450f) {
                            currentDriveScore = (currentDriveScore + 0.5f).coerceIn(0f, 100f)
                        } else if (deltaRpm > 600f) {
                            currentDriveScore = (currentDriveScore - 1.0f).coerceIn(0f, 100f)
                        }
                    }
                    lastShiftTargetRpm = null
                }

                overallScore = (overallScore * 0.999f + currentDriveScore * 0.001f).coerceIn(0f, 100f)
            }
        }

        lastTimestampMs = nowMs
        lastPedalPct = t.pedalPct ?: 0f

        TelemetryHub.tripMiles.value = currentTripMiles
        TelemetryHub.lifetimeMiles.value = lifetimeMiles
        TelemetryHub.currentDriveScore.value = currentDriveScore
        TelemetryHub.overallScore.value = overallScore

        TelemetryHub.currentRatingTier.value = DriverRatingTier.fromPoints(currentDriveScore)
        TelemetryHub.overallRatingTier.value = DriverRatingTier.fromPoints(overallScore)

        if (currentTripMiles > 0f) {
            repo.saveProfile(
                UserProfile(
                    driverRatingScore = currentDriveScore,
                    overallScore = overallScore,
                    lifetimeMiles = lifetimeMiles
                )
            )
        }
    }
}
