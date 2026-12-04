package ir.sedalock.app.lock

// SedaLock — AuditLogStore.
//
// !!! UNCOMPILED — این فایل در این ماشین کامپایل نشده است !!!
// این VM نه Android SDK دارد، نه Java و نه Kotlin compiler.
// نخستین بیلد Gradle (assembleDebug) دروازهٔ راستی‌آزمایی این فایل است.
//
// Append-only local audit log, one JSON object per line, in the app's
// internal storage (context.filesDir/audit/events.jsonl — private to the
// app, no storage permission needed, no other app can read it).
//
// Contract (matches the TS bridge `getLocalAuditLogs` return exactly):
//   { id, timestampMs, source, cosineScore, phraseMatched, outcome }
//   - id: UUID string.
//   - source: "ambient" | "remote_fcm" | "manual" | "test".
//   - outcome: the server vocabulary where applicable — MATCH_LOCKED,
//     REJECTED_SPEAKER, REJECTED_PHRASE, REJECTED_SPOOF,
//     SERVICE_STOPPED, LOCK_ACKED, LOCK_FAILED. Events that have no
//     server counterpart (device-admin enabled/disabled) use the
//     explicit outcomes ADMIN_ENABLED / ADMIN_DISABLED instead of
//     shoehorning them into the server list; the TS sheet falls back
//     to the raw outcome string for unknown values.
//   - The JSON keys are camelCase, identical to the data-class fields,
//     so Worker C's plugin can pass events through verbatim.
//
// Rules: at most 200 events (oldest dropped on write); thread-safe
// (one lock guards every file operation); a corrupt line is skipped on
// read, never crashes the caller; a failed write is logged and
// swallowed — audit logging must never crash the guard or a lock.
// Only java.io + org.json (built into Android) — no new dependencies.
//
// Test seam: [logToDirectory] / [getEventsFromDirectory] take a plain
// File so the JVM unit tests can use a temp dir instead of a Context.

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileWriter
import java.util.UUID

object AuditLogStore {

    private const val TAG = "SedaLockAudit"

    /** Maximum retained events; older events are dropped on write. */
    const val MAX_EVENTS = 200

    private const val DIRECTORY_NAME = "audit"
    private const val FILE_NAME = "events.jsonl"

    private val fileLock = Any()

    data class AuditEvent(
        val id: String,
        val timestampMs: Long,
        val source: String,
        val cosineScore: Float?,
        val phraseMatched: Boolean,
        val outcome: String,
    )

    /** Convenience factory: fresh UUID + now, caller supplies the rest. */
    fun create(
        source: String,
        outcome: String,
        cosineScore: Float? = null,
        phraseMatched: Boolean = false,
        timestampMs: Long = System.currentTimeMillis(),
        id: String = UUID.randomUUID().toString(),
    ): AuditEvent = AuditEvent(
        id = id,
        timestampMs = timestampMs,
        source = source,
        cosineScore = cosineScore,
        phraseMatched = phraseMatched,
        outcome = outcome,
    )

    /** Appends [event] to the internal-storage log. Never throws. */
    fun log(context: Context, event: AuditEvent) {
        logToDirectory(auditDir(context), event)
    }

    /** Returns up to [limit] events, newest first. Never throws. */
    fun getEvents(context: Context, limit: Int): List<AuditEvent> =
        getEventsFromDirectory(auditDir(context), limit)

    /** File-based core of [log]; used directly by the JVM unit tests. */
    fun logToDirectory(directory: File, event: AuditEvent) {
        synchronized(fileLock) {
            try {
                if (!directory.exists()) directory.mkdirs()
                val file = File(directory, FILE_NAME)
                FileWriter(file, true).use { writer ->
                    writer.append(eventToJson(event)).append('\n')
                }
                trimToCapLocked(directory)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to write audit event", e)
            }
        }
    }

    /** File-based core of [getEvents]; used directly by the JVM unit tests. */
    fun getEventsFromDirectory(directory: File, limit: Int): List<AuditEvent> {
        synchronized(fileLock) {
            return try {
                val file = File(directory, FILE_NAME)
                if (!file.exists()) return emptyList()
                val events = file.readLines()
                    .filter { it.isNotBlank() }
                    .mapNotNull { line ->
                        runCatching { jsonToEvent(line) }.getOrNull()
                    }
                events.takeLast(limit.coerceAtLeast(0)).reversed()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to read audit events", e)
                emptyList()
            }
        }
    }

    private fun auditDir(context: Context): File =
        File(context.filesDir, DIRECTORY_NAME)

    /** Drops oldest lines until at most MAX_EVENTS remain. Callers hold [fileLock]. */
    private fun trimToCapLocked(directory: File) {
        val file = File(directory, FILE_NAME)
        if (!file.exists()) return
        val lines = file.readLines().filter { it.isNotBlank() }
        if (lines.size <= MAX_EVENTS) return
        val kept = lines.takeLast(MAX_EVENTS)
        FileWriter(file, false).use { writer ->
            kept.forEach { writer.append(it).append('\n') }
        }
    }

    private fun eventToJson(event: AuditEvent): String {
        val obj = JSONObject()
        obj.put("id", event.id)
        obj.put("timestampMs", event.timestampMs)
        obj.put("source", event.source)
        if (event.cosineScore == null) {
            obj.put("cosineScore", JSONObject.NULL)
        } else {
            obj.put("cosineScore", event.cosineScore.toDouble())
        }
        obj.put("phraseMatched", event.phraseMatched)
        obj.put("outcome", event.outcome)
        return obj.toString()
    }

    private fun jsonToEvent(line: String): AuditEvent {
        val obj = JSONObject(line)
        val cosineScore = if (obj.isNull("cosineScore")) {
            null
        } else {
            val value = obj.optDouble("cosineScore")
            if (value.isNaN()) null else value.toFloat()
        }
        return AuditEvent(
            id = obj.optString("id"),
            timestampMs = obj.optLong("timestampMs"),
            source = obj.optString("source"),
            cosineScore = cosineScore,
            phraseMatched = obj.optBoolean("phraseMatched"),
            outcome = obj.optString("outcome"),
        )
    }
}
