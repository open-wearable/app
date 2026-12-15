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

    private fun startStreamService() {
        val intent = Intent(this, SensorStreamService::class.java)
        ContextCompat.startForegroundService(this, intent)
    }
}

@Composable
private fun Dashboard(command: (String) -> Unit) {
    val s by WatchStats.state.collectAsState()
    val d by WatchDiagnostics.state.collectAsState()
    MaterialTheme {
        Column(
            modifier = Modifier.fillMaxSize().background(Color.Black)
                .verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Text("OpenWearables", fontSize = 16.sp, fontWeight = FontWeight.Bold,
                color = Color.White, textAlign = TextAlign.Center)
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
            if (d.enabled) {
                Spacer(Modifier.height(8.dp))
                Text("Diagnostics 0.1.2", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.White)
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
                DebugButton("Flush Samsung") { command("flush") }
                DebugButton("Reconnect Samsung") { command("sdk") }
                DebugButton("Clear report / counts") { command("clear") }
                DebugText("RX = raw samples; queued ≠ BLE delivered. Δ = raw max-min since clear.")
                d.trackers.forEach { (name, t) ->
                    if (name in listOf("PPG","HR","ACC","TEMP","ECG","GYRO","MAG","BARO","LIGHT")) {
                        Spacer(Modifier.height(6.dp))
                        Text("$name · ${t.state}", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Color.White)
                        DebugText("RX ${t.received} / Q ${t.queued}\nReject ${t.rejected} / Drop ${t.dropped}")
                        DebugText("Age: ${t.lastAgeSeconds?.let { "${it}s" } ?: "—"}")
                        DebugText(t.lastRaw)
                        DebugText(t.ranges)
                        if (t.reasons != "—") DebugText(t.reasons)
                        if (t.error.isNotEmpty()) DebugText(t.error)
                    }
                }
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
