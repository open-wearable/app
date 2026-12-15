package tb.sw

/** Per-tracker counters. Callers serialize access. No Android or Samsung dependency. */
internal class DiagnosticCounters {
    var received = 0L
        private set
    var queued = 0L
        private set
    var sent = 0L
        private set
    var rejected = 0L
        private set
    var dropped = 0L
        private set
    var lastRaw = "—"
        private set
    var lastAt: Long? = null
        private set
    private val reasons = linkedMapOf<String, Long>()
    private val statuses = linkedMapOf<String, Long>()
    private val ranges = linkedMapOf<String, Pair<Double, Double>>()

    fun receive(now: Long) { received++; lastAt = now }
    fun raw(raw: String, vararg values: Pair<String, Number?>) {
        lastRaw = raw
        for ((key, number) in values) {
            val n = number?.toDouble() ?: continue
            if (!n.isFinite()) continue
            val range = ranges[key]
            ranges[key] = if (range == null) n to n else minOf(range.first, n) to maxOf(range.second, n)
        }
    }
    fun status(key: String, value: Int?) {
        val k = "$key=$value"
        val bucket = if (k in statuses || statuses.size < 48) k else "Other"
        statuses[bucket] = (statuses[bucket] ?: 0L) + 1
    }
    fun reject(reason: String) { rejected++; reasons[reason] = (reasons[reason] ?: 0L) + 1 }
    fun queued(success: Boolean) { if (success) queued++ else dropped++ }
    fun sent() { sent++ }
    fun rangesText() = ranges.entries.joinToString(" | ") { (key, r) ->
        "$key ${r.first}..${r.second} (Δ ${r.second - r.first})"
    }.ifEmpty { "—" }
    fun reasonsText() = reasons.entries.joinToString(", ") { "${it.key}=${it.value}" }.ifEmpty { "—" }
    fun statusesText() = statuses.entries.joinToString(", ") { "${it.key}:${it.value}" }.ifEmpty { "—" }
    fun clear() {
        received = 0; queued = 0; sent = 0; rejected = 0; dropped = 0
        lastRaw = "—"; lastAt = null; ranges.clear(); reasons.clear(); statuses.clear()
    }
}
