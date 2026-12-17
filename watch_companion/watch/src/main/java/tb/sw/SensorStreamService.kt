package tb.sw

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import tb.sw.shared.SensorProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Long-running foreground service. Owns the Samsung sensor bridge and the GATT
 * server; routes SDK callbacks to BLE notifications.
 *
 * Continuous streams (PPG/HR/ACC/Temp/EDA) flow whenever at least one owner
 * holds a streaming reference. Two owners exist:
 *   - `"ui"` — held while the dashboard Activity is in the foreground.
 *   - `"ble"` — held between BLE central START_STREAM and STOP_STREAM commands.
 *
 * Either is sufficient — sensors run while the user is looking, while a phone
 * is subscribed, or both. They stop only when both have released.
 *
 * On-demand measurements (ECG/BIA/MF-BIA/SpO2/SweatLoss) are independent of
 * this reference count: they fire when their command arrives, regardless of
 * UI state, and produce a one-shot result.
 */
class SensorStreamService : Service() {

    companion object {
        const val ACTION_DIAGNOSTIC = "tb.sw.DIAGNOSTIC"
        const val EXTRA_COMMAND = "command"
        const val TAG = "SensorStreamService"
        const val CHANNEL_ID = "tbwatchsensors_stream"
        const val NOTIFICATION_ID = 42
        const val OWNER_BLE = "ble"
        const val OWNER_UI = "ui"
    }

    /** Returned to the Activity when it binds. UI uses this to acquire/release. */
    inner class LocalBinder : Binder() {
        // In the research variant the PC owns the acquisition lifecycle.
        fun acquireUi() = Unit
        fun releaseUi() = Unit
    }

    private val binder = LocalBinder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var bridge: SamsungSensorBridge
    private lateinit var androidBridge: AndroidSensorBridge
    private lateinit var gatt: SensorGattServer
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile private var sessionId: Int = 0
    private var continuousJob: Job? = null
    private var ondemandJob: Job? = null
    private var ecgTimeout: Job? = null
    private val commands = Handler(Looper.getMainLooper())
    @Volatile private var bleActive = false
    @Volatile private var localActive = false
    private var localTimeout: Job? = null
    private var selectedMask = WatchDiagnostics.ALL
    private var ppgMode = "RGB"
    private val debugEnabled get() = WatchDiagnostics.state.value.enabled

    private fun showOptions(message: String = "") {
        WatchDiagnostics.options(
            if (bleActive) routingMask and WatchDiagnostics.ALL else selectedMask,
            ppgMode, localActive, bleActive, routingMask, message,
        )
    }

    private fun localStop() {
        localTimeout?.cancel()
        localTimeout = null
        if (localActive) {
            localActive = false
            bridge.release(OWNER_UI)
            androidBridge.release(OWNER_UI)
        }
    }

    private fun localStart() {
        if (bleActive || localActive || WatchStats.state.value.activeMeasurement != "—") {
            showOptions("Stop the active test first")
            return
        }
        bridge.select(selectedMask, ppgMode)
        localActive = true
        androidBridge.select(0xF0) // Local diagnostics explicitly test all four Android sensors.
        androidBridge.acquire(OWNER_UI)
        bridge.acquire(OWNER_UI)
        localTimeout = scope.launch {
            delay(180_000)
            commands.post { localStop(); showOptions("Local test finished") }
        }
        showOptions("Local test: 180 s maximum")
    }

    private fun diagnosticCommand(command: String) {
        if (!debugEnabled) return
        when (command) {
            "clear" -> WatchDiagnostics.clear()
            "stop" -> {
                localStop()
                if (!bleActive) cancelEcg()
                showOptions("Local test stopped")
            }
            "start" -> localStart()
            "ecg" -> {
                if (bleActive || localActive) showOptions("Stop continuous acquisition first")
                else handleCommand(0x10.toByte())
            }
            "ppg_probe", "temp_probe", "spo2_probe" -> {
                if (bleActive || localActive || WatchStats.state.value.activeMeasurement != "—") {
                    showOptions("Stop acquisition first")
                } else {
                    val name = when (command) {
                        "ppg_probe" -> "PPG_ON_DEMAND"
                        "temp_probe" -> "TEMP_ON_DEMAND"
                        else -> "SpO2"
                    }
                    if (bridge.startProbe(name)) {
                        ecgTimeout?.cancel()
                        ecgTimeout = scope.launch {
                            delay(30_000)
                            commands.post { cancelEcg(); pushStatus(); showOptions("Probe finished") }
                        }
                        showOptions("$name: 30 s maximum")
                    } else showOptions("$name unavailable; see tracker state")
                }
            }
            "flush" -> bridge.flushContinuous()
            "sdk" -> {
                if (bleActive || localActive || WatchStats.state.value.activeMeasurement != "—")
                    showOptions("Stop acquisition first")
                else { bridge.disconnect(); bridge.connect(); showOptions("SDK reconnect requested") }
            }
            else -> {
                if (bleActive || localActive || WatchStats.state.value.activeMeasurement != "—") {
                    showOptions("Stop acquisition before selecting trackers")
                    return
                }
                when (command) {
                    "all" -> { selectedMask = WatchDiagnostics.ALL; ppgMode = "RGB" }
                    "ppg" -> selectedMask = selectedMask xor WatchDiagnostics.PPG
                    "hr" -> selectedMask = selectedMask xor WatchDiagnostics.HR
                    "acc" -> selectedMask = selectedMask xor WatchDiagnostics.ACC
                    "temp" -> selectedMask = selectedMask xor WatchDiagnostics.TEMP
                    "rgb", "green", "red", "ir" -> {
                        ppgMode = command.uppercase()
                        selectedMask = selectedMask or WatchDiagnostics.PPG
                    }
                }
                bridge.select(selectedMask, ppgMode)
                showOptions("Selection updated")
            }
        }
    }
    // Every PC data target is Off until explicitly enabled. The continuous
    // acquisition group is internal and follows the routing mask automatically.
    @Volatile private var routingMask = 0
    private fun routed(bit: Int) = bleActive && (routingMask and (1 shl bit)) != 0

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Idle"))

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "TbWatchSensors:StreamWakeLock",
        ).apply {
            setReferenceCounted(false)
            acquire(24 * 60 * 60 * 1000L)
        }

        WatchDiagnostics.init(this)
        bridge = SamsungSensorBridge(this)
        androidBridge = AndroidSensorBridge(this)
        if (debugEnabled) WatchDiagnostics.capabilities(android = androidBridge.inventory())
        showOptions()
        gatt = SensorGattServer(this).apply {
            commandListener = { cmd -> commands.post { handleCommand(cmd) }; Unit }
            disconnectListener = {
                commands.post {
                    bleStop()
                    routingMask = 0 // avoid stale enabled bits on reconnection
                    cancelEcg()
                    pushStatus()
                }
                Unit
            }
        }
        bridge.connect()
        gatt.start()

        // Continuous fanout always runs — it's a no-op when nothing is in
        // the flow channels, and starts delivering as soon as a tracker
        // activates (which happens when someone calls acquire()).
        startContinuousFanout()
        startOnDemandFanout()

        // Samsung batches continuous data when the display is off.
        // Flush on the main command handler; do not rely on screen-on tracking.
        scope.launch {
            while (true) {
                delay(2_000)
                commands.post {
                    if ((bleActive || localActive) && !pm.isInteractive) bridge.flushContinuous()
                    pushStatus()
                }
            }
        }
        pushStatus()

        // Stats refresh loop.
        val startMs = System.currentTimeMillis()
        scope.launch {
            while (true) {
                delay(1_000)
                val uptime = (System.currentTimeMillis() - startMs) / 1000
                val isStreaming = bleActive
                val currentSession = sessionId
                val dropped = bridge.droppedPackets + androidBridge.droppedPackets + gatt.notificationDrops
                val battery = readBatteryPercent().toInt() and 0xFF
                WatchStats.computeRates(uptime)
                WatchStats.update {
                    copy(
                        streaming = isStreaming,
                        sessionId = currentSession,
                        droppedPackets = dropped,
                        batteryPct = battery,
                    )
                }
                if (debugEnabled) WatchDiagnostics.publish(
                    "sdk=${WatchStats.state.value.samsungSdkState} adv=${WatchStats.state.value.gattAdvertising} subs=${WatchStats.state.value.gattSubscribers} bytes/s=${WatchStats.state.value.bytesPerSec} lost=$dropped"
                )
                // Update the notification text so the OS shows the current state.
                val notifText = if (isStreaming) "Streaming" else "Idle"
                runCatching { startForeground(NOTIFICATION_ID, buildNotification(notifText)) }
            }
        }
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Sensor stream", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(state: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("OpenWearables DCES")
            .setContentText(state)
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .setOngoing(true)
            .build()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else 0
        if (type != 0) {
            startForeground(NOTIFICATION_ID,
                buildNotification(if (bridge.isStreaming) "Streaming" else "Idle"), type)
        }
        if (intent?.action == ACTION_DIAGNOSTIC) {
            intent.getStringExtra(EXTRA_COMMAND)?.let { diagnosticCommand(it) }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        continuousJob?.cancel()
        ondemandJob?.cancel()
        ecgTimeout?.cancel()
        localTimeout?.cancel()
        commands.removeCallbacksAndMessages(null)
        runCatching { tb.sw.vario.VarioState.audio.release() }
        bleActive = false
        androidBridge.release(OWNER_BLE)
        androidBridge.release(OWNER_UI)
        bridge.disconnect()
        gatt.stop()
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        scope.cancel()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    // -- Command handling ---------------------------------------------------

    private fun handleCommand(cmd: Byte) {
        val value = cmd.toInt() and 0xff
        val oldMask = routingMask
        when (value) {
            // Kept only for compatibility with the earlier wire protocol.
            // New app versions never display or send a group switch.
            0x01 -> if (routingMask != 0) bleStart()
            0x02 -> {
                bleStop()
                routingMask = 0
            }
            0x10 -> {
                cancelEcg()
                localStop()
                if (bridge.startEcgMeasurement()) {
                    ecgTimeout = scope.launch {
                        delay(30_000)
                        commands.post { cancelEcg(); pushStatus() }
                    }
                }
            }
            0x1f -> cancelEcg()
            0x20 -> Unit
            in 0x30..0x37 -> routingMask = routingMask or (1 shl (value - 0x30))
            in 0x40..0x47 -> routingMask = routingMask and (1 shl (value - 0x40)).inv()
            else -> Log.d(TAG, "Unsupported research command $value")
        }

        // Per-stream targets drive the acquisition lifecycle. The last Off
        // stops Samsung and Android acquisition, with no second group button.
        if (value in 0x30..0x47) {
            when {
                routingMask == 0 -> {
                    if (bleActive) bleStop()
                }
                !bleActive -> bleStart()
                routingMask != oldMask -> {
                    // Only restart the Samsung trackers when their physical
                    // selection changes. Android sensors have their own mask.
                    if ((oldMask xor routingMask) and WatchDiagnostics.ALL != 0) {
                        bridge.release(OWNER_BLE)
                        bridge.select(routingMask and WatchDiagnostics.ALL, "RGB")
                        bridge.acquire(OWNER_BLE)
                    }
                    if ((oldMask xor routingMask) and 0xF0 != 0) {
                        androidBridge.select(routingMask)
                    }
                }
            }
            if (routingMask != oldMask) {
                Log.i(TAG, "PC output mask=$routingMask, continuous group=$bleActive")
            }
        }
        showOptions()
        pushStatus()
    }

    private fun bleStart() {
        if (bleActive) return
        localStop()
        cancelEcg()
        // A PC route set to Off really stops that physical tracker.
        // Sampling rates remain fixed by Samsung; no arbitrary Hz control.
        bridge.select(routingMask and WatchDiagnostics.ALL, "RGB")
        ppgMode = "RGB"
        sessionId++
        bleActive = true
        // The working Android sensors do not depend on Samsung's SDK policy.
        androidBridge.select(routingMask)
        androidBridge.acquire(OWNER_BLE)
        bridge.acquire(OWNER_BLE)
        showOptions("PC acquisition")
        Log.i(TAG, "BLE central started streaming, session=$sessionId")
    }

    private fun bleStop() {
        if (!bleActive) return
        bleActive = false
        gatt.clearPendingData()
        bridge.release(OWNER_BLE)
        androidBridge.release(OWNER_BLE)
        showOptions()
        Log.i(TAG, "BLE central stopped streaming")
    }

    private fun cancelEcg() {
        ecgTimeout?.cancel()
        ecgTimeout = null
        bridge.cancelOnDemand()
    }

    // -- Fanout: bridge → BLE notifications --------------------------------

    private fun startContinuousFanout() {
        continuousJob = scope.launch {
            launch { bridge.ppgFlow.collect { if (routed(0)) gatt.notifyPpg(it.toBytes()) } }
            launch { bridge.hrFlow.collect { if (routed(1)) gatt.notifyHr(it.toBytes()) } }
            launch { bridge.accFlow.collect { if (routed(2)) gatt.notifyAcc(it.toBytes()) } }
            launch { bridge.tempFlow.collect { if (routed(3)) gatt.notifyTemp(it.toBytes()) } }
            launch { bridge.edaFlow.collect { /* unsupported in this research profile */ } }
            launch { androidBridge.gyroFlow.collect { if (routed(4)) gatt.notifyGyro(it.toBytes()) } }
            launch { androidBridge.magFlow.collect { if (routed(5)) gatt.notifyMag(it.toBytes()) } }
            launch {
                androidBridge.baroFlow.collectLatest { pkt ->
                    if (routed(6)) gatt.notifyBaro(pkt.toBytes())
                    tb.sw.vario.VarioState.onPressureSample(pkt.pressureHpa)
                }
            }
            launch { androidBridge.lightFlow.collect { if (routed(7)) gatt.notifyLight(it.toBytes()) } }
        }
    }

    private fun startOnDemandFanout() {
        ondemandJob = scope.launch {
            launch { bridge.ecgFlow.collect { gatt.notifyEcg(it.toBytes()) } }
            launch { bridge.biaFlow.collectLatest { gatt.notifyBia(it.toBytes()) } }
            launch { bridge.mfbiaFlow.collectLatest { gatt.notifyMfBia(it.toBytes()) } }
            launch { bridge.spo2Flow.collectLatest { gatt.notifySpO2(it.toBytes()) } }
            launch { bridge.sweatFlow.collectLatest { gatt.notifySweat(it.toBytes()) } }
        }
    }

    // -- Status -------------------------------------------------------------

    private fun pushStatus() {
        val battery = readBatteryPercent()
        val active = when (WatchStats.state.value.activeMeasurement) {
            "ECG" -> SensorProtocol.MEASURE_ECG
            "BIA" -> SensorProtocol.MEASURE_BIA
            "MF-BIA" -> SensorProtocol.MEASURE_MFBIA
            "SpO2" -> SensorProtocol.MEASURE_SPO2
            "Sweat" -> SensorProtocol.MEASURE_SWEAT
            else -> SensorProtocol.MEASURE_NONE
        }
        val pkt = SensorProtocol.StatusPacket(
            sessionId = sessionId,
            droppedPackets = (bridge.droppedPackets + androidBridge.droppedPackets + gatt.notificationDrops)
                .coerceAtMost(Short.MAX_VALUE.toInt()).toShort(),
            batteryPercent = battery,
            streaming = bleActive,
            sampleRateHz = 25,
            activeMeasurement = active,
            pad2 = 0x44430000 or routingMask,
        )
        gatt.notifyStatus(pkt.toBytes())
    }

    private fun readBatteryPercent(): Byte {
        return try {
            val bm = getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
            val capacity = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            if (capacity in 0..100) capacity.toByte() else (-1).toByte()
        } catch (_: Throwable) { (-1).toByte() }
    }
}
