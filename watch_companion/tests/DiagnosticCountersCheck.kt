package tb.sw

/** Run with kotlinc DiagnosticCounters.kt DiagnosticCountersCheck.kt -include-runtime -d checks.jar. */
fun main() {
    val c = DiagnosticCounters()
    c.receive(1)
    c.raw("missing", "G" to null, "R" to Double.NaN)
    c.reject("Missing channel")
    check(c.received == 1L && c.rejected == 1L && c.rangesText() == "—")
    c.receive(2)
    c.raw("real", "G" to 100, "R" to 0)
    c.status("G", 0)
    c.queued(true)
    c.sent()
    c.receive(3)
    c.raw("real", "G" to 120, "R" to 0)
    c.status("G", 0)
    c.queued(false)
    check(c.received == 3L && c.queued == 1L && c.sent == 1L && c.dropped == 1L)
    check(c.lastAt == 3L && c.rangesText() == "G 100.0..120.0 (Δ 20.0) | R 0.0..0.0 (Δ 0.0)")
    check(c.statusesText() == "G=0:2" && c.reasonsText() == "Missing channel=1")
    repeat(100) { c.status("G", it + 1) }
    check(c.statusesText().contains("Other:53"))
    c.clear()
    check(c.received == 0L && c.queued == 0L && c.sent == 0L && c.rejected == 0L && c.dropped == 0L)
    check(c.lastAt == null && c.rangesText() == "—" && c.statusesText() == "—" && c.reasonsText() == "—")
    println("DiagnosticCounters: all checks passed")
}
