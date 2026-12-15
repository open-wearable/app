package tb.sw.presentation

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import tb.sw.SensorStreamService
import tb.sw.WatchStats
import tb.sw.WatchDiagnostics

/** Acquisition is controlled by the PC, not by opening or closing this dashboard. */
class MainActivity : ComponentActivity() {
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (missingPermissions().isEmpty()) startStreamService()
        else WatchStats.update { copy(samsungSdkState = "Permissions required") }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { Dashboard(::diagnosticCommand) }
        val missing = missingPermissions()
        if (missing.isEmpty()) startStreamService()
        else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun missingPermissions(): List<String> {
        val needed = mutableListOf(Manifest.permission.BODY_SENSORS,
            Manifest.permission.ACTIVITY_RECOGNITION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            needed += Manifest.permission.BLUETOOTH_ADVERTISE
            needed += Manifest.permission.BLUETOOTH_CONNECT
            needed += Manifest.permission.BLUETOOTH_SCAN
        }
        return needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
    }

    private fun diagnosticCommand(command: String) {
        if (missingPermissions().isNotEmpty()) {
            permissionLauncher.launch(missingPermissions().toTypedArray())
            return
        }
        val intent = Intent(this, SensorStreamService::class.java)
            .setAction(SensorStreamService.ACTION_DIAGNOSTIC)
            .putExtra(SensorStreamService.EXTRA_COMMAND, command)
        ContextCompat.startForegroundService(this, intent)
    }

    override fun onPause() {
        super.onPause()
        // Local on-demand probes require a foreground activity.
        val d = WatchDiagnostics.state.value
        if (d.enabled && !d.pc && WatchStats.state.value.activeMeasurement != "—") {
            startService(Intent(this, SensorStreamService::class.java)
                .setAction(SensorStreamService.ACTION_DIAGNOSTIC)
                .putExtra(SensorStreamService.EXTRA_COMMAND, "stop"))
        }
    }

    private fun startStreamService() {
        val intent = Intent(this, SensorStreamService::class.java)
        ContextCompat.startForegroundService(this, intent)
    }
}

@Composable
private fun Dashboard(command: (String) -> Unit) {
    val s by WatchStats.state.collectAsState()
    val d by WatchDiagnostics.state.collectAsState()
    var page by remember { mutableStateOf("Home") }
    val scroll = rememberScrollState()
    androidx.compose.runtime.LaunchedEffect(page) { scroll.scrollTo(0) }
    MaterialTheme {
        Column(
            modifier = Modifier.fillMaxSize().background(Color.Black)
                .verticalScroll(scroll).padding(horizontal = 24.dp, vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Text("OpenWearables", fontSize = 16.sp, fontWeight = FontWeight.Bold,
                color = Color.White, textAlign = TextAlign.Center)
            if (page != "Home") DebugButton("← Home") { page = "Home" }
            if (page == "Home") {
            Text(
                if (s.gattConnections > 0) "PC connected" else
                    if (s.gattAdvertising) "Ready to connect" else "BLE starting",
                fontSize = 14.sp,
                color = if (s.gattAdvertising) Color(0xFF66BB6A) else Color(0xFFFFA726),
                textAlign = TextAlign.Center,
            )
            Text(if (s.streaming) "Acquiring" else "Idle", fontSize = 15.sp,
                color = if (s.streaming) Color(0xFF66BB6A) else Color.LightGray)
            Text("Battery: " + if (s.batteryPct in 0..100) "${s.batteryPct}%" else "—",
                fontSize = 13.sp, color = Color.White)
            Text("Samsung: ${s.samsungSdkState}", fontSize = 13.sp, textAlign = TextAlign.Center,
                color = if (s.samsungSdkState == "Connected") Color.White else Color(0xFFFFA726))
            if (s.trackerIssue.isNotEmpty()) {
                Text(s.trackerIssue, fontSize = 12.sp, color = Color(0xFFFFA726),
                    textAlign = TextAlign.Center)
            }
            Text("PPG ${rate(s.ppgRateHz)} · HR ${rate(s.hrRateHz)}",
                fontSize = 13.sp, textAlign = TextAlign.Center, color = Color.White)
            Text("ACC ${rate(s.accRateHz)} · Gyro ${rate(s.gyroRateHz)}",
                fontSize = 13.sp, textAlign = TextAlign.Center, color = Color.White)
            Text("Subscriptions: ${s.gattSubscribers} · Lost: ${s.droppedPackets}",
                fontSize = 12.sp, textAlign = TextAlign.Center, color = Color.LightGray)
            if (s.activeMeasurement != "—") {
                Text(s.activeMeasurement, fontSize = 14.sp, color = Color.White)
            }
            }
            if (d.enabled) {
                if (page == "Home") {
                    DebugText("Diagnostics 0.1.2")
                    DebugButton("Controls") { page = "Controls" }
                    DebugButton("Sensor readings") { page = "Readings" }
                    DebugButton("Capabilities") { page = "Capabilities" }
                }
                if (page == "Controls") {
                Text(if (d.local) "LOCAL TEST" else if (d.pc) "PC STREAM" else "Idle",
                    fontSize = 14.sp, color = Color(0xFF66BB6A))
                if (d.message.isNotEmpty()) DebugText(d.message)
                DebugText("Select Samsung trackers before Start or PC group On.")
                DebugButton("All trackers") { command("all") }
                listOf("PPG" to WatchDiagnostics.PPG, "HR / IBI" to WatchDiagnostics.HR,
                    "ACC" to WatchDiagnostics.ACC, "TEMP" to WatchDiagnostics.TEMP).forEach { (name, bit) ->
                    DebugButton("$name: " + if (d.mask and bit != 0) "ON" else "OFF") {
                        command(when (bit) {
                            WatchDiagnostics.PPG -> "ppg"
                            WatchDiagnostics.HR -> "hr"
                            WatchDiagnostics.ACC -> "acc"
                            else -> "temp"
                        })
                    }
                }
                DebugText("PPG LEDs: ${d.ppgMode} (single LED: local only)")
                listOf("RGB", "GREEN", "RED", "IR").forEach { mode ->
                    DebugButton(mode) { command(mode.lowercase()) }
                }
                DebugButton("Start local (3 min)") { command("start") }
                DebugButton("Stop local / ECG") { command("stop") }
                DebugButton("ECG (30 s)") { command("ecg") }
                DebugButton("PPG probe (30 s)") { command("ppg_probe") }
                DebugButton("Temp probe (30 s)") { command("temp_probe") }
                DebugButton("SpO2 probe (30 s)") { command("spo2_probe") }
                DebugButton("Flush Samsung") { command("flush") }
                DebugButton("Reconnect Samsung") { command("sdk") }
                DebugButton("Clear report / counts") { command("clear") }
                DebugButton("Readings") { page = "Readings" }
                }
                if (page == "Readings") {
                    DebugText("Choose a sensor")
                    d.trackers.forEach { (name, t) ->
                        DebugButton("$name · RX ${t.received}") { page = name }
                    }
                }
                d.trackers[page]?.let { t ->
                    DebugButton("← Readings") { page = "Readings" }
                    Text("$page · ${t.state}", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    DebugText("RX ${t.received} / Q ${t.queued}\nSent ${t.sent} / Reject ${t.rejected} / Drop ${t.dropped}")
                    DebugText("Age: ${t.lastAgeSeconds?.let { "${it}s" } ?: "—"}")
                    DebugText(t.lastRaw)
                    DebugText(t.ranges)
                    DebugText("Statuses: ${t.statuses}")
                    if (t.reasons != "—") DebugText(t.reasons)
                    if (t.error.isNotEmpty()) DebugText(t.error)
                    DebugText("Sent = Android BLE completion, not PC receipt. Δ = raw max-min since clear.")
                }
                if (page == "Capabilities") {
                Text("Supported Samsung trackers", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color.White)
                DebugText(d.sdkTypes)
                Text("Android sensor inventory", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color.White)
                DebugText(d.androidTypes)
                DebugText("Report: ${WatchDiagnostics.REPORT}")
                if (d.reportIssue.isNotEmpty()) DebugText(d.reportIssue)
                }
            }
        }
    }
}

private fun rate(value: Float): String = if (value > 0f) "${value.toInt()} Hz" else "—"

@Composable
private fun DebugText(value: String) {
    Text(value, fontSize = 12.sp, color = Color.LightGray, textAlign = TextAlign.Center)
}

@Composable
private fun DebugButton(label: String, action: () -> Unit) {
    Text(label, fontSize = 14.sp, color = Color.White, textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().background(Color(0xFF263746), RoundedCornerShape(18.dp))
            .clickable(onClick = action).padding(vertical = 10.dp, horizontal = 4.dp))
}
