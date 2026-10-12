package com.example.otgfastbootflasher.data

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class HistoryEntry(val timeMs: Long, val title: String, val result: String, val lines: List<String>)

/** Redacted operation history kept in the app's private storage. It never leaves the device unless the user exports it. */
class HistoryStore(app: Application) {
    private val file = File(app.filesDir, "history.json")

    fun load(): List<HistoryEntry> {
        if (!file.exists()) return emptyList()
        return try {
            val arr = JSONArray(file.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val l = o.getJSONArray("lines")
                HistoryEntry(o.getLong("t"), o.getString("title"), o.getString("result"), (0 until l.length()).map { l.getString(it) })
            }
        } catch (_: Exception) {
            emptyList() // a damaged history file must never block the app
        }
    }

    fun save(entries: List<HistoryEntry>) {
        val arr = JSONArray()
        entries.takeLast(MAX_ENTRIES).forEach { e ->
            arr.put(JSONObject().put("t", e.timeMs).put("title", e.title).put("result", e.result).put("lines", JSONArray(e.lines)))
        }
        val tmp = File(file.parentFile, "history.json.tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(file)) { file.writeText(arr.toString()); tmp.delete() }
    }

    fun clear() { file.delete() }

    private companion object { const val MAX_ENTRIES = 200 }
}
