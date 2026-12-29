package com.shilapi.xcertplay

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Three-partition in-memory event ring buffer for HUD and connection diagnostics:
 * 1. Boot Pinned (<= 64 KB / 160 entries): freezes once full, preserving cold-start evidence.
 * 2. Last-Session Init (<= 32 KB / 80 entries): cleared on new session start, freezes once full.
 * 3. Rolling Ring (<= 256 KB / 1500 entries): evicts oldest, coalesces repeated messages.
 *
 * Hot-path writes perform no regex redaction and no disk I/O; redaction happens on read/export.
 */
internal object DiagnosticLogBuffer {
    const val BOOT_MAX_BYTES = 64 * 1024
    const val BOOT_MAX_ENTRIES = 160
    const val SESSION_MAX_BYTES = 32 * 1024
    const val SESSION_MAX_ENTRIES = 80
    const val ROLLING_MAX_BYTES = 256 * 1024
    const val ROLLING_MAX_ENTRIES = 1500
    const val MAX_MESSAGE_CHARS = 512
    private const val COALESCE_WINDOW_MS = 30_000L
    private const val MAX_MILESTONES = 8
    private const val OVERHEAD_BYTES = 40

    data class LogEntry(
        val atMillis: Long,
        val level: Char,
        val tag: String,
        val message: String,
        var times: Int = 1,
        var lastMillis: Long = atMillis,
    ) {
        val approxBytes: Int get() = OVERHEAD_BYTES + tag.length + message.length
        fun snapshot(): LogEntry = copy()
    }

    data class Milestone(val offsetMillis: Long, val label: String)

    private class Partition(private val maxBytes: Int, private val maxEntries: Int, private val freezeWhenFull: Boolean) {
        val entries = ArrayDeque<LogEntry>()
        var bytes = 0
            private set
        var frozen = false
            private set

        fun append(atMillis: Long, level: Char, tag: String, message: String) {
            if (freezeWhenFull && frozen) return
            val last = entries.lastOrNull()
            if (last != null && last.level == level && last.tag == tag && last.message == message &&
                atMillis - last.lastMillis <= COALESCE_WINDOW_MS) {
                last.times++
                last.lastMillis = atMillis
                return
            }
            val entry = LogEntry(atMillis, level, tag, message)
            val entryBytes = entry.approxBytes
            if (freezeWhenFull && (entries.size >= maxEntries || bytes + entryBytes > maxBytes)) {
                frozen = true
                return
            }
            while (!freezeWhenFull && entries.isNotEmpty() &&
                (entries.size >= maxEntries || bytes + entryBytes > maxBytes)) {
                val removed = entries.removeFirst()
                bytes -= removed.approxBytes
            }
            entries.addLast(entry)
            bytes += entryBytes
        }

        fun freeze() {
            frozen = true
        }

        fun clear() {
            entries.clear()
            bytes = 0
            frozen = false
        }
    }

    private val lock = Any()
    private val bootPinned = Partition(BOOT_MAX_BYTES, BOOT_MAX_ENTRIES, freezeWhenFull = true)
    private val sessionInit = Partition(SESSION_MAX_BYTES, SESSION_MAX_ENTRIES, freezeWhenFull = true)
    private val rolling = Partition(ROLLING_MAX_BYTES, ROLLING_MAX_ENTRIES, freezeWhenFull = false)
    private val milestones = ArrayList<Milestone>(MAX_MILESTONES)
    @Volatile var processStartMillis: Long = System.currentTimeMillis()
        private set

    init {
        milestones.add(Milestone(0L, "init"))
    }

    fun recordMilestone(label: String, nowMillis: Long = System.currentTimeMillis()) {
        val clean = label.trim().take(32)
        if (clean.isEmpty()) return
        synchronized(lock) {
            if (milestones.size >= MAX_MILESTONES) return
            if (milestones.lastOrNull()?.label == clean) return
            val offset = (nowMillis - processStartMillis).coerceAtLeast(0L)
            milestones.add(Milestone(offset, clean))
        }
    }

    fun beginSession(nowMillis: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            bootPinned.freeze()
            sessionInit.clear()
            val offset = (nowMillis - processStartMillis).coerceAtLeast(0L)
            if (milestones.size < MAX_MILESTONES && milestones.lastOrNull()?.label != "sess") {
                milestones.add(Milestone(offset, "sess"))
            }
        }
    }

    fun record(level: Char, tag: String, message: String, nowMillis: Long = System.currentTimeMillis()) {
        if (DiagnosticRedactor.neverExported(message)) return
        val normalizedLevel = when (level) {
            'E', 'W', 'I', 'D' -> level
            else -> 'I'
        }
        val cleanTag = tag.trim().take(16).ifEmpty { "GEN" }
        val bounded = message.trim().take(MAX_MESSAGE_CHARS)
        if (bounded.isEmpty()) return
        synchronized(lock) {
            if (isHighValueEvent(normalizedLevel, cleanTag, bounded)) {
                bootPinned.append(nowMillis, normalizedLevel, cleanTag, bounded)
                sessionInit.append(nowMillis, normalizedLevel, cleanTag, bounded)
            }
            rolling.append(nowMillis, normalizedLevel, cleanTag, bounded)
        }
    }

    /** Unidirectional bridge from [WheelKeyLog.note] without altering WheelKeyLog internals. */
    fun recordWheelNote(message: String, nowMillis: Long = System.currentTimeMillis()) {
        if (message.startsWith("Ecarx HUD: push") || message.startsWith("Ecarx HUD: tla")) return
        val (level, tag) = classifyWheelNote(message)
        record(level, tag, message, nowMillis)
    }

    fun snapshots(): Triple<List<LogEntry>, List<LogEntry>, List<LogEntry>> = synchronized(lock) {
        Triple(
            bootPinned.entries.map { it.snapshot() },
            sessionInit.entries.map { it.snapshot() },
            rolling.entries.map { it.snapshot() },
        )
    }

    fun milestoneSnapshots(): List<Milestone> = synchronized(lock) { milestones.toList() }

    /**
     * Collects redacted error/warning events for the QR code: always keeps the earliest cold-start
     * boot error first, followed by the newest unique errors from session/rolling.
     */
    fun extractErrorEntries(maxCount: Int = 8): List<LogEntry> {
        val (boot, session, roll) = snapshots()
        val firstBootErr = boot.firstOrNull { it.level == 'E' || it.level == 'W' }
        val recentDesc = (roll + session).asReversed().filter { it.level == 'E' || it.level == 'W' }
        val out = ArrayList<LogEntry>(maxCount)
        val seen = HashSet<String>()
        fun tryAdd(entry: LogEntry) {
            if (out.size >= maxCount) return
            val redacted = DiagnosticRedactor.redact(entry.message) ?: return
            val key = "${entry.tag}|$redacted"
            if (seen.add(key)) out.add(entry.copy(message = redacted))
        }
        firstBootErr?.let(::tryAdd)
        for (entry in recentDesc) {
            tryAdd(entry)
            if (out.size >= maxCount) break
        }
        return out
    }

    /** Redacted timeline lines appended to the full txt diagnostic report. */
    fun reportLines(): List<String> {
        val (boot, session, roll) = snapshots()
        val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        fun format(prefix: String, entries: List<LogEntry>): List<String> = entries.mapNotNull { e ->
            val safe = DiagnosticRedactor.redact(e.message) ?: return@mapNotNull null
            val rep = if (e.times > 1) " x${e.times}" else ""
            "$prefix ${time.format(Date(e.atMillis))} ${e.level}/${e.tag}: $safe$rep"
        }
        val lines = ArrayList<String>()
        lines += format("[BOOT]", boot)
        if (session.isNotEmpty()) lines += format("[SESS]", session)
        val rollErrors = roll.filter { it.level == 'E' || it.level == 'W' }.takeLast(40)
        if (rollErrors.isNotEmpty()) lines += format("[ERR]", rollErrors)
        return lines
    }

    private fun isHighValueEvent(level: Char, tag: String, message: String): Boolean {
        if (level == 'E' || level == 'W') return true
        return tag in PINNED_TAGS || message.startsWith("HUD ") || message.startsWith("Ecarx HUD:")
    }

    private fun classifyWheelNote(message: String): Pair<Char, String> {
        val lower = message.lowercase()
        val isErr = "failed" in lower || "rejected" in lower || "tripped" in lower ||
            "exception" in lower || "rc=false" in lower || "rc=null" in lower ||
            "unavailable" in lower || "pick=none" in lower
        val level = when {
            "failed" in lower || "tripped" in lower || "exception" in lower -> 'E'
            isErr -> 'W'
            else -> 'I'
        }
        val tag = when {
            message.startsWith("HUD displays:") -> "DISP"
            message.startsWith("HUD HAB") -> "HAB"
            message.startsWith("HUD presentation") || message.startsWith("HUD host:") -> "HOST"
            message.startsWith("Ecarx ") -> "ECX"
            else -> "NOTE"
        }
        return level to tag
    }

    private val PINNED_TAGS = setOf("BOOT", "DISP", "HAB", "ECX", "CP_CONN", "NAV", "HOST")

    internal fun resetForTest(startMillis: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            processStartMillis = startMillis
            bootPinned.clear()
            sessionInit.clear()
            rolling.clear()
            milestones.clear()
            milestones.add(Milestone(0L, "init"))
        }
    }
}
