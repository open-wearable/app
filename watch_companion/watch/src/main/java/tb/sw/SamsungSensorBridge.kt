package tb.sw

import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import com.samsung.android.service.health.tracking.ConnectionListener
import com.samsung.android.service.health.tracking.HealthTracker
import com.samsung.android.service.health.tracking.HealthTrackerException
import com.samsung.android.service.health.tracking.HealthTrackingService
import com.samsung.android.service.health.tracking.data.DataPoint
import com.samsung.android.service.health.tracking.data.HealthTrackerType
import com.samsung.android.service.health.tracking.data.PpgType
import com.samsung.android.service.health.tracking.data.ValueKey
import tb.sw.shared.SensorProtocol.AccPacket
import tb.sw.shared.SensorProtocol.BiaPacket
import tb.sw.shared.SensorProtocol.EcgPacket
import tb.sw.shared.SensorProtocol.EdaPacket
import tb.sw.shared.SensorProtocol.HrPacket
import tb.sw.shared.SensorProtocol.MfBiaPacket
import tb.sw.shared.SensorProtocol.PpgPacket
import tb.sw.shared.SensorProtocol.SpO2Packet
import tb.sw.shared.SensorProtocol.SweatPacket
import tb.sw.shared.SensorProtocol.TempPacket
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * Samsung Health Sensor SDK wrapper — exposes all ten data types.
 *
 *   Continuous trackers (acquired via [acquire]/[release] reference counting):
 *   streaming):
 *     - PPG raw (GREEN/RED/IR)
 *     - Heart rate continuous (with IBI list)
 *     - Accelerometer continuous
 *     - Skin temperature continuous
 *     - EDA continuous
 *
 *   On-demand trackers (started by explicit phone command, produce a single
 *   result then stop):
 *     - ECG on-demand
 *     - BIA on-demand
 *     - Multi-frequency BIA on-demand
 *     - SpO2 on-demand
 *     - Sweat loss (workout-based, toggle)
 *
 * Real-hardware only — connect() bails out cleanly if the Samsung Health
 * Tracking Service isn't installed (e.g., on the emulator). Trackers stay
 * off until explicitly started; idle = zero sensor draw.
 */
class SamsungSensorBridge(private val context: Context) {

    private companion object { const val TAG = "SamsungSensorBridge" }

    enum class Mode { Disconnected, Connecting, Connected }

    @Volatile var mode: Mode = Mode.Disconnected
        private set

    private var trackingService: HealthTrackingService? = null
    private var supportedTypes: Set<HealthTrackerType>? = null

    // Continuous trackers (active during streaming)
    private var ppgTracker: HealthTracker? = null
    private var hrTracker: HealthTracker? = null
    private var accTracker: HealthTracker? = null
    private var tempTracker: HealthTracker? = null
    private var edaTracker: HealthTracker? = null
    @Volatile private var continuousStarted: Boolean = false
    private var selectedMask = WatchDiagnostics.ALL
    private var ppgSelection = setOf(PpgType.GREEN, PpgType.RED, PpgType.IR)

    // Called on the service's main thread while no acquisition is running.
    fun select(mask: Int, mode: String) = synchronized(ownersLock) {
        check(owners.isEmpty()) { "Stop acquisition before changing trackers" }
        selectedMask = mask and WatchDiagnostics.ALL
        ppgSelection = when (mode) {
            "GREEN" -> setOf(PpgType.GREEN)
            "RED" -> setOf(PpgType.RED)
            "IR" -> setOf(PpgType.IR)
            else -> setOf(PpgType.GREEN, PpgType.RED, PpgType.IR)
        }
    }

    /**
     * Reference counting for the continuous trackers. Multiple owners can
     * request streaming simultaneously — UI when its screen is visible, the
     * BLE service when a central has issued START_STREAM. Trackers stay on
     * while at least one owner holds a reference, and shut down when the
     * last owner releases. This avoids stopping the sensors when only one
     * of them goes away (e.g. screen off, but a phone is still subscribed).
     */
    private val owners = mutableSetOf<String>()
    private val ownersLock = Any()

    // On-demand trackers (active only during a measurement window)
    private var ecgTracker: HealthTracker? = null
    private var probeTracker: HealthTracker? = null
    private var probeName: String? = null
    private var ecgLeadOff: Int? = null
    private var biaTracker: HealthTracker? = null
    private var mfbiaTracker: HealthTracker? = null
    private var spo2Tracker: HealthTracker? = null
    private var sweatTracker: HealthTracker? = null

    // -- Channels and flows ------------------------------------------------

    private val ppgCh    = Channel<PpgPacket>(capacity = 256)
    private val hrCh     = Channel<HrPacket>(capacity = 64)
    private val accCh    = Channel<AccPacket>(capacity = 256)
    private val tempCh   = Channel<TempPacket>(capacity = 16)
    private val edaCh    = Channel<EdaPacket>(capacity = 64)
    private val ecgCh    = Channel<EcgPacket>(capacity = 1024)
    private val biaCh    = Channel<BiaPacket>(capacity = 4)
    private val mfbiaCh  = Channel<MfBiaPacket>(capacity = 4)
    private val spo2Ch   = Channel<SpO2Packet>(capacity = 8)
    private val sweatCh  = Channel<SweatPacket>(capacity = 4)

    val ppgFlow:    Flow<PpgPacket>    = ppgCh.receiveAsFlow()
    val hrFlow:     Flow<HrPacket>     = hrCh.receiveAsFlow()
    val accFlow:    Flow<AccPacket>    = accCh.receiveAsFlow()
    val tempFlow:   Flow<TempPacket>   = tempCh.receiveAsFlow()
    val edaFlow:    Flow<EdaPacket>    = edaCh.receiveAsFlow()
    val ecgFlow:    Flow<EcgPacket>    = ecgCh.receiveAsFlow()
    val biaFlow:    Flow<BiaPacket>    = biaCh.receiveAsFlow()
    val mfbiaFlow:  Flow<MfBiaPacket>  = mfbiaCh.receiveAsFlow()
    val spo2Flow:   Flow<SpO2Packet>   = spo2Ch.receiveAsFlow()
    val sweatFlow:  Flow<SweatPacket>  = sweatCh.receiveAsFlow()

    @Volatile var droppedPackets: Int = 0
        private set

    // -- Connection lifecycle ----------------------------------------------

    private val connectionListener = object : ConnectionListener {
        override fun onConnectionSuccess() {
            Log.i(TAG, "Health Tracking Service connected")
            synchronized(ownersLock) {
                if (mode != Mode.Connecting) return
                mode = Mode.Connected
                supportedTypes = runCatching {
                    trackingService?.getTrackingCapability()?.getSupportHealthTrackerTypes()?.toSet()
                }.onFailure { Log.e(TAG, "Capability query failed", it) }.getOrNull()
                Log.i(TAG, "Supported trackers: $supportedTypes")
                WatchDiagnostics.capabilities(samsung = supportedTypes?.joinToString(", ") ?: "Query failed")
                WatchStats.update { copy(samsungSdkState = "Connected", trackerIssue = "") }
                // A START command may arrive before the asynchronous SDK callback.
                if (owners.isNotEmpty()) startContinuousInternal()
            }
        }

        override fun onConnectionEnded() {
            Log.i(TAG, "Health Tracking Service disconnected")
            synchronized(ownersLock) {
                mode = Mode.Disconnected
                stopContinuousInternal()
                supportedTypes = null
            }
            WatchStats.update { copy(samsungSdkState = "Disconnected") }
        }

        override fun onConnectionFailed(e: HealthTrackerException) {
            Log.e(TAG, "Health Tracking Service connection failed: ${e.errorCode} ${e.message}")
            mode = Mode.Disconnected
            WatchDiagnostics.capabilities(samsung = "Connection error ${e.errorCode}: ${e.message}")
            WatchStats.update { copy(samsungSdkState = "SDK error ${e.errorCode}") }
        }
    }

    fun connect() {
        if (mode != Mode.Disconnected) return
        mode = Mode.Connecting
        WatchStats.update { copy(samsungSdkState = "Connecting…") }

        val installed = try {
            context.packageManager.getPackageInfo("com.samsung.android.service.health", 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
        if (!installed) {
            Log.w(TAG, "Samsung Health Service not installed; bridge stays disconnected")
            mode = Mode.Disconnected
            WatchStats.update { copy(samsungSdkState = "Service not installed") }
            return
        }

        try {
            trackingService = HealthTrackingService(connectionListener, context)
            trackingService?.connectService()
        } catch (t: Throwable) {
            Log.e(TAG, "Health Tracking Service init failed: ${t.message}")
            mode = Mode.Disconnected
            WatchStats.update {
                copy(samsungSdkState = "Init error: ${t.message ?: "unknown"}")
            }
        }
    }

    fun disconnect() {
        synchronized(ownersLock) {
            owners.clear()
            stopContinuousInternal()
        }
        stopAllOnDemand()
        runCatching { trackingService?.disconnectService() }
        trackingService = null
        mode = Mode.Disconnected
    }

    // -- Continuous trackers (reference-counted) ---------------------------

    /**
     * Acquire a streaming reference for the given tag. Idempotent per tag —
     * calling acquire("ui") twice still counts as a single owner. If this
     * is the first acquisition, the trackers start; otherwise it's free.
     */
    fun acquire(tag: String) {
        synchronized(ownersLock) {
            owners += tag
            WatchStats.update { copy(streamOwners = owners.size) }
            if (mode == Mode.Disconnected) connect()
            if (mode == Mode.Connected && !continuousStarted) startContinuousInternal()
        }
    }

    /**
     * Release the reference held by [tag]. If this was the last owner,
     * the trackers stop. Safe to call when not held — no-op.
     */
    fun release(tag: String) {
        synchronized(ownersLock) {
            if (!owners.remove(tag)) return
            WatchStats.update { copy(streamOwners = owners.size) }
            if (owners.isEmpty()) stopContinuousInternal()
        }
    }

    /** True iff at least one owner is currently holding a reference. */
    val isStreaming: Boolean
        get() = synchronized(ownersLock) { owners.isNotEmpty() }

    private fun startContinuousInternal() {
        if (continuousStarted) return
        val service = trackingService ?: return
        if (mode != Mode.Connected) return

        WatchStats.update { copy(trackerIssue = "") }
        ppgTracker = if (selectedMask and WatchDiagnostics.PPG != 0) attachContinuous(
            service, HealthTrackerType.PPG_CONTINUOUS,
            ppgArg = ppgSelection,
            onData = { onPpg(it) }, name = "PPG",
        ) else null
        hrTracker = if (selectedMask and WatchDiagnostics.HR != 0) attachContinuous(
            service, HealthTrackerType.HEART_RATE_CONTINUOUS,
            onData = { onHr(it) }, name = "HR",
        ) else null
        accTracker = if (selectedMask and WatchDiagnostics.ACC != 0) attachContinuous(
            service, HealthTrackerType.ACCELEROMETER_CONTINUOUS,
            onData = { onAcc(it) }, name = "ACC",
        ) else null
        tempTracker = if (selectedMask and WatchDiagnostics.TEMP != 0) attachContinuous(
            service, HealthTrackerType.SKIN_TEMPERATURE_CONTINUOUS,
            onData = { onTemp(it) }, name = "TEMP",
        ) else null
        // EDA is outside the DCES profile and may not exist on Watch5.

        continuousStarted = listOf(ppgTracker, hrTracker, accTracker, tempTracker).any { it != null }
        Log.i(TAG, "Trackers registered PPG=${ppgTracker != null} HR=${hrTracker != null} ACC=${accTracker != null} TEMP=${tempTracker != null}")
    }

    fun flushContinuous() {
        synchronized(ownersLock) {
            if (!continuousStarted) return
            listOfNotNull(ppgTracker, hrTracker, accTracker, tempTracker).forEach {
                runCatching { it.flush() }.onFailure { error ->
                    Log.w(TAG, "Tracker flush failed: ${error.message}")
                }
            }
        }
    }

    private fun stopContinuousInternal() {
        if (!continuousStarted) return
        listOf(ppgTracker, hrTracker, accTracker, tempTracker, edaTracker)
            .forEach { runCatching { it?.unsetEventListener() } }
        ppgTracker = null; hrTracker = null
        accTracker = null; tempTracker = null
        edaTracker = null
        continuousStarted = false
        listOf("PPG", "HR", "ACC", "TEMP").forEach { WatchDiagnostics.lifecycle(it, "Stopped") }
        Log.i(TAG, "Continuous trackers stopped")
    }

    // -- On-demand trackers ------------------------------------------------

    /**
     * Generic helper. Wraps `service.getHealthTracker(...)` with try/catch
     * because trackers may not be available on every device (e.g. some
     * watches lack BIA hardware).
     */
    private fun attachContinuous(
        service: HealthTrackingService,
        type: HealthTrackerType,
        ppgArg: Set<PpgType>? = null,
        onData: (DataPoint) -> Unit,
        name: String,
    ): HealthTracker? {
        WatchDiagnostics.lifecycle(name, "Starting")
        if (supportedTypes?.contains(type) == false) {
            reportTrackerIssue(name, "Not supported by watch")
            WatchDiagnostics.lifecycle(name, "Unsupported", type.toString())
            return null
        }
        return runCatching {
            val tracker = if (ppgArg != null) {
                service.getHealthTracker(type, ppgArg)
            } else service.getHealthTracker(type)
            tracker.setEventListener(object : HealthTracker.TrackerEventListener {
                private var firstBatch = true
                override fun onDataReceived(list: MutableList<DataPoint>) {
                    if (firstBatch && list.isNotEmpty()) {
                        firstBatch = false
                        Log.i(TAG, "$name first batch: ${list.size} data points")
                    }
                    for (dp in list) {
                        WatchDiagnostics.received(name)
                        runCatching { onData(dp) }.onFailure {
                            WatchDiagnostics.reject(name, "Decode exception")
                            WatchDiagnostics.lifecycle(name, "Decode error", it.message ?: "Unknown")
                        }
                    }
                }
                override fun onFlushCompleted() = Unit
                override fun onError(error: HealthTracker.TrackerError) {
                    reportTrackerIssue(name, error.toString())
                }
            })
            WatchDiagnostics.lifecycle(name, "Registered")
            tracker
        }.onFailure {
            reportTrackerIssue(name, it.message ?: "Tracker unavailable")
        }.getOrNull()
    }

    private fun reportTrackerIssue(name: String, message: String) {
        val issue = "$name: $message"
        Log.w(TAG, issue)
        WatchDiagnostics.lifecycle(name, "Error", message)
        WatchStats.update { copy(trackerIssue = issue) }
    }

    private fun attachOnDemand(
        service: HealthTrackingService,
        type: HealthTrackerType,
        onData: (DataPoint) -> Unit,
        name: String,
    ): HealthTracker? = attachContinuous(service, type, null, onData, name)

    // Local, time-limited alternatives exposed by Samsung since SDK 1.3.
    // These are diagnostic-only; the current PC wire format stays unchanged.
    fun startProbe(name: String): Boolean {
        if (mode != Mode.Connected) return false
        val service = trackingService ?: return false
        val type = when (name) {
            "PPG_ON_DEMAND" -> HealthTrackerType.PPG_ON_DEMAND
            "TEMP_ON_DEMAND" -> HealthTrackerType.SKIN_TEMPERATURE_ON_DEMAND
            "SpO2" -> HealthTrackerType.SPO2_ON_DEMAND
            else -> return false
        }
        stopAllOnDemand()
        probeName = name
        probeTracker = attachContinuous(service, type,
            ppgArg = if (name == "PPG_ON_DEMAND") ppgSelection else null,
            onData = { dp ->
                when (name) {
                    "PPG_ON_DEMAND" -> readPpg(dp, name, localOnly = true)
                    "TEMP_ON_DEMAND" -> readTemp(dp, name, localOnly = true)
                    "SpO2" -> {
                        val oxygen = dp.getValue(ValueKey.SpO2Set.SPO2)
                        val hr = dp.getValue(ValueKey.SpO2Set.HEART_RATE)
                        val status = dp.getValue(ValueKey.SpO2Set.STATUS)
                        val accuracy = dp.getValue(ValueKey.SpO2Set.ACCURACY_FLAG)
                        WatchDiagnostics.raw(name, "t=${dp.timestamp} SpO2=$oxygen HR=$hr status=$status accuracy=$accuracy",
                            "SpO2" to oxygen, "HR" to hr)
                        WatchDiagnostics.status(name, "status", status)
                    }
                }
            }, name = name)
        if (probeTracker == null) { probeName = null; return false }
        WatchStats.update { copy(activeMeasurement = name) }
        return true
    }

    fun startEcgMeasurement(): Boolean {
        if (mode != Mode.Connected) return false
        val service = trackingService ?: return false
        stopOnDemand(ecgTracker); ecgTracker = null
        ecgLeadOff = null
        ecgTracker = attachOnDemand(service, HealthTrackerType.ECG_ON_DEMAND,
            onData = { onEcg(it) }, name = "ECG")
        if (ecgTracker != null) {
            Log.i(TAG, "ECG measurement started")
            WatchStats.update { copy(activeMeasurement = "ECG") }
            return true
        }
        return false
    }

    fun startBiaMeasurement(): Boolean {
        if (mode != Mode.Connected) return false
        val service = trackingService ?: return false
        stopOnDemand(biaTracker); biaTracker = null
        biaTracker = attachOnDemand(service, HealthTrackerType.BIA_ON_DEMAND,
            onData = { onBia(it) }, name = "BIA")
        if (biaTracker != null) {
            Log.i(TAG, "BIA measurement started")
            WatchStats.update { copy(activeMeasurement = "BIA") }
            return true
        }
        return false
    }

    fun startMfBiaMeasurement(): Boolean {
        if (mode != Mode.Connected) return false
        val service = trackingService ?: return false
        stopOnDemand(mfbiaTracker); mfbiaTracker = null
        mfbiaTracker = attachOnDemand(service, HealthTrackerType.MF_BIA_ON_DEMAND,
            onData = { onMfBia(it) }, name = "MFBIA")
        if (mfbiaTracker != null) {
            Log.i(TAG, "MF-BIA measurement started")
            WatchStats.update { copy(activeMeasurement = "MF-BIA") }
            return true
        }
        return false
    }

    fun startSpO2Measurement(): Boolean {
        if (mode != Mode.Connected) return false
        val service = trackingService ?: return false
        stopOnDemand(spo2Tracker); spo2Tracker = null
        spo2Tracker = attachOnDemand(service, HealthTrackerType.SPO2_ON_DEMAND,
            onData = { onSpO2(it) }, name = "SpO2")
        if (spo2Tracker != null) {
            Log.i(TAG, "SpO2 measurement started")
            WatchStats.update { copy(activeMeasurement = "SpO2") }
            return true
        }
        return false
    }

    fun toggleSweatMeasurement(): Boolean {
        if (mode != Mode.Connected) return false
        if (sweatTracker != null) {
            stopOnDemand(sweatTracker); sweatTracker = null
            WatchStats.update { copy(activeMeasurement = "—") }
            Log.i(TAG, "Sweat-loss tracker stopped")
            return true
        }
        val service = trackingService ?: return false
        sweatTracker = attachOnDemand(service, HealthTrackerType.SWEAT_LOSS,
            onData = { onSweat(it) }, name = "SWEAT")
        if (sweatTracker != null) {
            Log.i(TAG, "Sweat-loss tracker started (workout)")
            WatchStats.update { copy(activeMeasurement = "Sweat") }
            return true
        }
        return false
    }

    fun cancelOnDemand() {
        stopAllOnDemand()
        WatchStats.update { copy(activeMeasurement = "—") }
        listOf("ECG", "BIA", "MFBIA", "SpO2", "SWEAT").forEach { WatchDiagnostics.lifecycle(it, "Stopped") }
        Log.i(TAG, "On-demand measurements cancelled")
    }

    private fun stopAllOnDemand() {
        stopOnDemand(probeTracker); probeTracker = null
        probeName?.let { WatchDiagnostics.lifecycle(it, "Stopped") }
        probeName = null
        stopOnDemand(ecgTracker); ecgTracker = null
        stopOnDemand(biaTracker); biaTracker = null
        stopOnDemand(mfbiaTracker); mfbiaTracker = null
        stopOnDemand(spo2Tracker); spo2Tracker = null
        stopOnDemand(sweatTracker); sweatTracker = null
    }

    private fun stopOnDemand(t: HealthTracker?) {
        runCatching { t?.unsetEventListener() }
    }

    // -- DataPoint decoders ------------------------------------------------

    private fun nowTs(): Int = SystemClock.elapsedRealtime().toInt()

    private fun onPpg(dp: DataPoint) = readPpg(dp, "PPG", localOnly = false)

    private fun readPpg(dp: DataPoint, name: String, localOnly: Boolean) {
        val ts = dp.timestamp.toInt()
        // Only ask for keys whose LED was actually requested.
        val green = if (PpgType.GREEN in ppgSelection) dp.getValue(ValueKey.PpgSet.PPG_GREEN) else null
        val red = if (PpgType.RED in ppgSelection) dp.getValue(ValueKey.PpgSet.PPG_RED) else null
        val ir = if (PpgType.IR in ppgSelection) dp.getValue(ValueKey.PpgSet.PPG_IR) else null
        val gs = if (PpgType.GREEN in ppgSelection) dp.getValue(ValueKey.PpgSet.GREEN_STATUS) else null
        val rs = if (PpgType.RED in ppgSelection) dp.getValue(ValueKey.PpgSet.RED_STATUS) else null
        val ins = if (PpgType.IR in ppgSelection) dp.getValue(ValueKey.PpgSet.IR_STATUS) else null
        WatchDiagnostics.raw(name, "t=${dp.timestamp} G=$green ($gs) R=$red ($rs) IR=$ir ($ins)",
            "G" to green, "R" to red, "IR" to ir)
        WatchDiagnostics.status(name, "G", gs)
        WatchDiagnostics.status(name, "R", rs)
        WatchDiagnostics.status(name, "IR", ins)
        if (localOnly || ppgSelection.size != 3) return
        // The current PC protocol requires all three channels. Single-LED
        // tests are local only; do not fill absent channels with zeros.
        if (green == null || red == null || ir == null) {
            WatchDiagnostics.reject("PPG", "Missing channel (local raw available)")
            return
        }
        if (listOf(gs, rs, ins).any { it != null && it < 0 }) {
            WatchDiagnostics.reject("PPG", "Negative status")
            return
        }
        val ok = ppgCh.trySend(PpgPacket(ts, green, red, ir, 0)).isSuccess
        WatchDiagnostics.queued("PPG", ok)
        if (ok) WatchStats.onPpgSample(green, red, ir) else droppedPackets++
    }

    private fun onHr(dp: DataPoint) {
        val ts = dp.timestamp.toInt()
        val hr = dp.getValue(ValueKey.HeartRateSet.HEART_RATE)
        val hrStatus = dp.getValue(ValueKey.HeartRateSet.HEART_RATE_STATUS)
        val intervals = dp.getValue(ValueKey.HeartRateSet.IBI_LIST).orEmpty()
        val statuses = dp.getValue(ValueKey.HeartRateSet.IBI_STATUS_LIST).orEmpty()
        WatchDiagnostics.raw("HR", "t=${dp.timestamp} bpm=$hr status=$hrStatus IBI=$intervals IBI_STATUS=$statuses",
            "BPM" to hr)
        WatchDiagnostics.status("HR", "HR", hrStatus)
        statuses.forEach { WatchDiagnostics.status("HR", "IBI", it) }
        val bpm = (if (hr != null && hr > 0 && (hrStatus == null || hrStatus == 1)) hr else 0).toShort()
        val ibi = intervals.zip(statuses).firstOrNull { (v, s) -> v > 0 && s == 0 }?.first?.toShort() ?: 0.toShort()
        if (bpm <= 0 && ibi <= 0) {
            WatchDiagnostics.reject("HR", "No valid HR or IBI")
            return
        }
        val ok = hrCh.trySend(HrPacket(ts, bpm, ibi)).isSuccess
        WatchDiagnostics.queued("HR", ok)
        if (ok) WatchStats.onHrSample(bpm.toInt(), ibi.toInt()) else droppedPackets++
    }

    private fun onAcc(dp: DataPoint) {
        val ts = dp.timestamp.toInt()
        val rawX = dp.getValue(ValueKey.AccelerometerSet.ACCELEROMETER_X)
        val rawY = dp.getValue(ValueKey.AccelerometerSet.ACCELEROMETER_Y)
        val rawZ = dp.getValue(ValueKey.AccelerometerSet.ACCELEROMETER_Z)
        val status = dp.getValue(ValueKey.AccelerometerSet.STATUS)
        WatchDiagnostics.raw("ACC", "t=${dp.timestamp} X=$rawX Y=$rawY Z=$rawZ status=$status", "X" to rawX, "Y" to rawY, "Z" to rawZ)
        WatchDiagnostics.status("ACC", "status", status)
        if (rawX == null || rawY == null || rawZ == null) {
            WatchDiagnostics.reject("ACC", "Missing axis")
            return
        }
        val k = 9.80665f / 4096f
        val x = rawX.toFloat() * k; val y = rawY.toFloat() * k; val z = rawZ.toFloat() * k
        val ok = accCh.trySend(AccPacket(ts, x, y, z)).isSuccess
        WatchDiagnostics.queued("ACC", ok)
        if (ok) WatchStats.onAccSample(x, y, z) else droppedPackets++
    }

    private fun onTemp(dp: DataPoint) = readTemp(dp, "TEMP", localOnly = false)

    private fun readTemp(dp: DataPoint, name: String, localOnly: Boolean) {
        val ts = dp.timestamp.toInt()
        val skin = dp.getValue(ValueKey.SkinTemperatureSet.OBJECT_TEMPERATURE)
        val ambient = dp.getValue(ValueKey.SkinTemperatureSet.AMBIENT_TEMPERATURE)
        val status = dp.getValue(ValueKey.SkinTemperatureSet.STATUS)
        WatchDiagnostics.raw(name, "t=${dp.timestamp} skin=$skin ambient=$ambient status=$status",
            "Skin" to skin, "Ambient" to ambient)
        WatchDiagnostics.status(name, "status", status)
        if (localOnly) return
        if (skin == null || ambient == null) {
            WatchDiagnostics.reject("TEMP", "Missing temperature")
            return
        }
        if (status != null && status != 0) {
            WatchDiagnostics.reject("TEMP", "Nonzero status")
            return
        }
        if (!skin.isFinite() || !ambient.isFinite()) {
            WatchDiagnostics.reject("TEMP", "Nonfinite temperature")
            return
        }
        val ok = tempCh.trySend(TempPacket(ts, skin, ambient)).isSuccess
        WatchDiagnostics.queued("TEMP", ok)
        if (ok) WatchStats.onTempSample(skin, ambient) else droppedPackets++
    }

    private fun onEda(dp: DataPoint) {
        val ts = nowTs()
        val sc = dp.getValue(ValueKey.EdaSet.SKIN_CONDUCTANCE) ?: 0f
        val st = dp.getValue(ValueKey.EdaSet.STATUS) ?: 0
        if (edaCh.trySend(EdaPacket(ts, sc, st)).isSuccess) {
            WatchStats.onEdaSample(sc, st)
        } else droppedPackets++
    }

    private fun onEcg(dp: DataPoint) {
        val ts = dp.timestamp.toInt()
        val mv = dp.getValue(ValueKey.EcgSet.ECG_MV)
        val minValue = dp.getValue(ValueKey.EcgSet.MIN_THRESHOLD_MV)
        val maxValue = dp.getValue(ValueKey.EcgSet.MAX_THRESHOLD_MV)
        val rawLead = dp.getValue(ValueKey.EcgSet.LEAD_OFF)
        val lead = rawLead?.also { ecgLeadOff = it } ?: ecgLeadOff
        val rawSeq = dp.getValue(ValueKey.EcgSet.SEQUENCE)
        val rawPpg = dp.getValue(ValueKey.EcgSet.PPG_GREEN)
        WatchDiagnostics.raw("ECG", "t=${dp.timestamp} mV=$mv lead=$rawLead effectiveLead=$lead min=$minValue max=$maxValue seq=$rawSeq PPG=$rawPpg", "mV" to mv)
        WatchDiagnostics.status("ECG", "lead", rawLead)
        if (mv == null || lead == null) {
            WatchDiagnostics.reject("ECG", "Missing waveform or lead status")
            return
        }
        if (lead != 0 || !mv.isFinite()) {
            WatchDiagnostics.reject("ECG", "Lead off or invalid waveform")
            return
        }
        val ok = ecgCh.trySend(EcgPacket(ts, mv, minValue ?: 0f, maxValue ?: 0f, lead, rawSeq ?: 0, rawPpg ?: 0)).isSuccess
        WatchDiagnostics.queued("ECG", ok)
        if (ok) WatchStats.onEcgSample(mv, false) else droppedPackets++
    }

    private fun onBia(dp: DataPoint) {
        val ts = nowTs()
        val pkt = BiaPacket(
            timestampMs = ts,
            status = dp.getValue(ValueKey.BiaSet.STATUS) ?: -1,
            bodyFatRatio = dp.getValue(ValueKey.BiaSet.BODY_FAT_RATIO) ?: 0f,
            bodyFatMassKg = dp.getValue(ValueKey.BiaSet.BODY_FAT_MASS) ?: 0f,
            totalBodyWaterKg = dp.getValue(ValueKey.BiaSet.TOTAL_BODY_WATER) ?: 0f,
            skeletalMuscleRatio = dp.getValue(ValueKey.BiaSet.SKELETAL_MUSCLE_RATIO) ?: 0f,
            skeletalMuscleMassKg = dp.getValue(ValueKey.BiaSet.SKELETAL_MUSCLE_MASS) ?: 0f,
            basalMetabolicRateKcal = dp.getValue(ValueKey.BiaSet.BASAL_METABOLIC_RATE) ?: 0f,
            fatFreeRatio = dp.getValue(ValueKey.BiaSet.FAT_FREE_RATIO) ?: 0f,
            fatFreeMassKg = dp.getValue(ValueKey.BiaSet.FAT_FREE_MASS) ?: 0f,
            impedanceMagnitudeOhm = dp.getValue(ValueKey.BiaSet.BODY_IMPEDANCE_MAGNITUDE) ?: 0f,
            impedancePhaseDeg = dp.getValue(ValueKey.BiaSet.BODY_IMPEDANCE_DEGREE) ?: 0f,
        )
        if (biaCh.trySend(pkt).isSuccess) {
            WatchStats.onBiaResult(pkt)
            WatchStats.update { copy(activeMeasurement = "—") }
            stopOnDemand(biaTracker); biaTracker = null
        } else droppedPackets++
    }

    private fun onMfBia(dp: DataPoint) {
        val ts = nowTs()
        val pkt = MfBiaPacket(
            timestampMs = ts,
            status = dp.getValue(ValueKey.MfBiaSet.STATUS) ?: -1,
            mag5kOhm = dp.getValue(ValueKey.MfBiaSet.BODY_IMPEDANCE_MAGNITUDE_5K) ?: 0f,
            phase5kDeg = dp.getValue(ValueKey.MfBiaSet.BODY_IMPEDANCE_PHASE_5K) ?: 0f,
            mag10kOhm = dp.getValue(ValueKey.MfBiaSet.BODY_IMPEDANCE_MAGNITUDE_10K) ?: 0f,
            phase10kDeg = dp.getValue(ValueKey.MfBiaSet.BODY_IMPEDANCE_PHASE_10K) ?: 0f,
            mag50kOhm = dp.getValue(ValueKey.MfBiaSet.BODY_IMPEDANCE_MAGNITUDE_50K) ?: 0f,
            phase50kDeg = dp.getValue(ValueKey.MfBiaSet.BODY_IMPEDANCE_PHASE_50K) ?: 0f,
            mag250kOhm = dp.getValue(ValueKey.MfBiaSet.BODY_IMPEDANCE_MAGNITUDE_250K) ?: 0f,
            phase250kDeg = dp.getValue(ValueKey.MfBiaSet.BODY_IMPEDANCE_PHASE_250K) ?: 0f,
        )
        if (mfbiaCh.trySend(pkt).isSuccess) {
            WatchStats.onMfBiaResult(pkt)
            WatchStats.update { copy(activeMeasurement = "—") }
            stopOnDemand(mfbiaTracker); mfbiaTracker = null
        } else droppedPackets++
    }

    private fun onSpO2(dp: DataPoint) {
        val ts = nowTs()
        val pkt = SpO2Packet(
            timestampMs = ts,
            status = dp.getValue(ValueKey.SpO2Set.STATUS) ?: -1,
            spo2Percent = dp.getValue(ValueKey.SpO2Set.SPO2) ?: 0,
            heartRateBpm = dp.getValue(ValueKey.SpO2Set.HEART_RATE) ?: 0,
            accuracyFlag = dp.getValue(ValueKey.SpO2Set.ACCURACY_FLAG) ?: 0,
        )
        if (spo2Ch.trySend(pkt).isSuccess) {
            WatchStats.onSpO2Sample(pkt)
            // status==2 (success) per Samsung docs — stop after a complete reading
            if (pkt.status == 2) {
                WatchStats.update { copy(activeMeasurement = "—") }
                stopOnDemand(spo2Tracker); spo2Tracker = null
            }
        } else droppedPackets++
    }

    private fun onSweat(dp: DataPoint) {
        val ts = nowTs()
        val pkt = SweatPacket(
            timestampMs = ts,
            status = dp.getValue(ValueKey.SweatLossSet.STATUS) ?: -1,
            sweatLossGrams = dp.getValue(ValueKey.SweatLossSet.SWEAT_LOSS) ?: 0f,
        )
        if (sweatCh.trySend(pkt).isSuccess) {
            WatchStats.onSweatResult(pkt)
        } else droppedPackets++
    }
}
