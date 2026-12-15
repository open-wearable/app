package tb.sw

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Debug-only diagnostics. Counts every callback, but publishes/logs a bounded
 * summary instead of flooding Logcat. Missing values are never replaced with 0.
 * No diagnostic data is added to the BLE protocol.
 */
object WatchDiagnostics {
    const val TAG = "WatchDiagnostics"
    const val REPORT = "sensor-diagnostics.txt"
    const val ALL = 15
    const val PPG = 1
    const val HR = 2
    const val ACC = 4
    const val TEMP = 8

    data class Tracker(
        val state: String = "Idle",
        val received: Long = 0,
        val queued: Long = 0,
        val sent: Long = 0,
        val rejected: Long = 0,
        val dropped: Long = 0,
        val lastRaw: String = "—",
        val ranges: String = "—",
        val reasons: String = "—",
        val statuses: String = "—",
        val lastAgeSeconds: Long? = null,
        val error: String = "",
    )

    data class Snapshot(
        val enabled: Boolean = false,
        val mask: Int = ALL,
        val ppgMode: String = "RGB",
        val local: Boolean = false,
        val pc: Boolean = false,
        val sdkTypes: String = "Unknown",
        val androidTypes: String = "Unknown",
        val trackers: Map<String, Tracker> = emptyMap(),
        val message: String = "",
        val routing: Int = 0x17,
        val reportIssue: String = "",
    )

    private class MutableTracker {
        var state = "Idle"
        var received = 0L
        var queued = 0L
        var sent = 0L
        var rejected = 0L
        var dropped = 0L
        var lastRaw = "—"
        var lastAt: Long? = null
        var error = ""
        val reasons = linkedMapOf<String, Long>()
        val statuses = linkedMapOf<String, Long>()
        val ranges = linkedMapOf<String, Pair<Double, Double>>()
    }

    private val lock = Any()
    private val data = linkedMapOf<String, MutableTracker>()
    private val _state = MutableStateFlow(Snapshot())
    val state = _state.asStateFlow()
    @Volatile private var enabled = false
    private var report: File? = null
    private var lastReport = 0L
    private var lastSignature: Any? = null
    private var reportIssue = ""
    private const val MAX_BYTES = 512 * 1024L
    private val names = listOf("PPG", "HR", "ACC", "TEMP", "ECG", "GYRO", "MAG", "BARO", "LIGHT",
        "PPG_ON_DEMAND", "TEMP_ON_DEMAND", "SpO2")

    fun init(context: Context) = synchronized(lock) {
        enabled = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        data.clear()
        if (enabled) names.forEach { data[it] = MutableTracker() }
        report = if (enabled) File(context.filesDir, REPORT) else null
        lastReport = 0
        lastSignature = null
        reportIssue = ""
        _state.value = Snapshot(enabled = enabled)
    }

    private fun tracker(name: String) = data.getOrPut(name) { MutableTracker() }

    fun options(mask: Int, ppgMode: String, local: Boolean, pc: Boolean, routing: Int,
                message: String = "") = synchronized(lock) {
        if (enabled) _state.value = _state.value.copy(mask = mask, ppgMode = ppgMode,
            local = local, pc = pc, routing = routing, message = message)
    }

    fun capabilities(samsung: String? = null, android: String? = null) = synchronized(lock) {
        if (enabled) _state.value = _state.value.copy(
            sdkTypes = samsung ?: _state.value.sdkTypes,
            androidTypes = android ?: _state.value.androidTypes)
    }

    fun lifecycle(name: String, value: String, error: String = "") = synchronized(lock) {
        if (enabled) {
            val t = tracker(name)
            t.state = value
            if (error.isNotEmpty()) t.error = error
            else if (value == "Starting") t.error = ""
        }
    }

    fun raw(name: String, raw: String, vararg values: Pair<String, Number?>) = synchronized(lock) {
        if (enabled) {
            val t = tracker(name)
            t.received++
            t.lastRaw = raw
            t.lastAt = SystemClock.elapsedRealtime()
            for ((key, number) in values) {
                val n = number?.toDouble() ?: continue
                if (!n.isFinite()) continue
                val range = t.ranges[key]
                t.ranges[key] = if (range == null) n to n else minOf(range.first, n) to maxOf(range.second, n)
            }
        }
    }

    fun status(name: String, key: String, value: Int?) = synchronized(lock) {
        if (enabled) {
            val t = tracker(name)
            val k = "$key=$value"
            val bucket = if (k in t.statuses || t.statuses.size < 48) k else "Other"
            t.statuses[bucket] = (t.statuses[bucket] ?: 0L) + 1
        }
    }

    fun sent(name: String) = synchronized(lock) {
        if (enabled) tracker(name).sent++
    }

    fun reject(name: String, reason: String) = synchronized(lock) {
        if (enabled) {
            val t = tracker(name)
            t.rejected++
            t.reasons[reason] = (t.reasons[reason] ?: 0L) + 1
        }
    }

    fun queued(name: String, success: Boolean) = synchronized(lock) {
        if (enabled) {
            val t = tracker(name)
            if (success) t.queued++ else t.dropped++
        }
    }

    fun clear() = synchronized(lock) {
        if (enabled) {
            data.values.forEach {
                it.received = 0; it.queued = 0; it.sent = 0; it.rejected = 0; it.dropped = 0
                it.lastRaw = "—"; it.lastAt = null; it.ranges.clear(); it.reasons.clear(); it.statuses.clear()
            }
            runCatching { report?.delete(); File(report?.parentFile, "$REPORT.old").delete() }
            lastReport = 0
            lastSignature = null
            reportIssue = ""
        }
    }

    fun publish(bleSummary: String) = synchronized(lock) {
        if (!enabled) return@synchronized
        val now = SystemClock.elapsedRealtime()
        val snapshot = _state.value.copy(trackers = data.mapValues { (_, t) ->
            Tracker(t.state, t.received, t.queued, t.sent, t.rejected, t.dropped, t.lastRaw,
                t.ranges.entries.joinToString(" | ") { (key, r) ->
                    "$key ${r.first}..${r.second} (Δ ${r.second - r.first})"
                }.ifEmpty { "—" },
                t.reasons.entries.joinToString(", ") { "${it.key}=${it.value}" }.ifEmpty { "—" },
                t.statuses.entries.joinToString(", ") { "${it.key}:${it.value}" }.ifEmpty { "—" },
                t.lastAt?.let { (now - it) / 1000 }, t.error)
        }, reportIssue = reportIssue)
        _state.value = snapshot
        if (lastReport != 0L && now - lastReport < 5000) return@synchronized
        // Do not rotate useful test history away with repeated idle summaries.
        val signature = snapshot.copy(trackers = snapshot.trackers.mapValues { (_, t) ->
            t.copy(lastAgeSeconds = null)
        })
        if (signature == lastSignature) return@synchronized
        lastSignature = signature
        lastReport = now
        val stamp = "wallMs=${System.currentTimeMillis()} elapsedMs=$now"
        val lines = buildList {
            add("$stamp local=${snapshot.local} pc=${snapshot.pc} mask=${snapshot.mask} PPG=${snapshot.ppgMode} routing=${snapshot.routing} $bleSummary")
            add("SDK: ${snapshot.sdkTypes}")
            add("Android: ${snapshot.androidTypes}")
            snapshot.trackers.forEach { (name, t) ->
                add("$name ${t.state} rx=${t.received} queued=${t.queued} sent=${t.sent} rejected=${t.rejected} dropped=${t.dropped} age=${t.lastAgeSeconds}s raw=${t.lastRaw} ranges=${t.ranges} reasons=${t.reasons} statuses=${t.statuses} error=${t.error}")
            }
        }
        lines.forEach { Log.i(TAG, it) }
        runCatching {
            report?.let { file ->
                if (file.length() >= MAX_BYTES) {
                    val previous = File(file.parentFile, "$REPORT.old")
                    previous.delete()
                    if (!file.renameTo(previous)) file.delete()
                }
                file.appendText(lines.joinToString("\n", postfix = "\n"))
            }
        }.onFailure {
            reportIssue = it.message ?: "Report write failed"
            Log.w(TAG, "Report write failed", it)
        }
    }
}
