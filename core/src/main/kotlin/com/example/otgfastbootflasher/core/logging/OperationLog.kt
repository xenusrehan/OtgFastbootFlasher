package com.example.otgfastbootflasher.core.logging

/**
 * In-memory ring buffer of redacted log lines. Nothing is written to disk or sent anywhere by this class; the app
 * decides whether to persist or export, and only with the user's explicit action.
 */
class OperationLog(
    private val redactor: () -> Redactor = { Redactor() },
    private val capacity: Int = 2_000,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class Line(val timeMs: Long, val text: String)

    private val lines = ArrayDeque<Line>()
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(Line) -> Unit>()

    fun add(text: String) {
        val line = Line(clock(), redactor().redact(text))
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > capacity) lines.removeFirst()
        }
        listeners.forEach { it(line) }
    }

    fun snapshot(): List<Line> = synchronized(lines) { lines.toList() }
    fun addListener(l: (Line) -> Unit) { listeners += l }
    fun removeListener(l: (Line) -> Unit) { listeners -= l }
    fun clear() = synchronized(lines) { lines.clear() }
}
