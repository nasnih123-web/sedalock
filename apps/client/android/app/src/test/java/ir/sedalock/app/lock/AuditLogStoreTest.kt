package ir.sedalock.app.lock

// SedaLock — AuditLogStore unit tests (pure JVM, JUnit4).
//
// !!! NOT RUN HERE — این تست‌ها در این ماشین اجرا نشده‌اند !!!
// این VM نه Java دارد، نه Kotlin compiler و نه Gradle؛ پس نه کامپایل
// شده‌اند، نه اجرا. نخستین بیلد Gradle (testDebugUnitTest) دروازهٔ
// راستی‌آزمایی آن‌هاست.
//
// Exercises the file-based seam (logToDirectory /
// getEventsFromDirectory) with a JUnit TemporaryFolder — no Context
// needed, so these run on the plain JVM.

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AuditLogStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun event(
        id: String,
        outcome: String,
        score: Float? = 0.91f,
    ): AuditLogStore.AuditEvent =
        AuditLogStore.AuditEvent(
            id = id,
            timestampMs = 1_700_000_000_000L,
            source = "test",
            cosineScore = score,
            phraseMatched = true,
            outcome = outcome,
        )

    @Test
    fun roundTrip_preservesAllFields() {
        val dir = tempFolder.newFolder("audit")
        val written = event("id-1", "MATCH_LOCKED", 0.87f)
        AuditLogStore.logToDirectory(dir, written)

        val events = AuditLogStore.getEventsFromDirectory(dir, 10)
        assertEquals(1, events.size)
        val read = events[0]
        assertEquals("id-1", read.id)
        assertEquals(1_700_000_000_000L, read.timestampMs)
        assertEquals("test", read.source)
        assertEquals(0.87f, read.cosineScore)
        assertTrue(read.phraseMatched)
        assertEquals("MATCH_LOCKED", read.outcome)
    }

    @Test
    fun roundTrip_nullCosineScoreSurvives() {
        val dir = tempFolder.newFolder("audit")
        AuditLogStore.logToDirectory(dir, event("id-1", "REJECTED_PHRASE", null))

        val events = AuditLogStore.getEventsFromDirectory(dir, 10)
        assertEquals(1, events.size)
        assertNull(events[0].cosineScore)
    }

    @Test
    fun getEvents_returnsNewestFirst() {
        val dir = tempFolder.newFolder("audit")
        AuditLogStore.logToDirectory(dir, event("id-1", "REJECTED_SPEAKER"))
        AuditLogStore.logToDirectory(dir, event("id-2", "REJECTED_PHRASE"))
        AuditLogStore.logToDirectory(dir, event("id-3", "MATCH_LOCKED"))

        val events = AuditLogStore.getEventsFromDirectory(dir, 10)
        assertEquals(listOf("id-3", "id-2", "id-1"), events.map { it.id })
    }

    @Test
    fun getEvents_respectsLimit() {
        val dir = tempFolder.newFolder("audit")
        repeat(5) { i ->
            AuditLogStore.logToDirectory(dir, event("id-$i", "MATCH_LOCKED"))
        }

        val events = AuditLogStore.getEventsFromDirectory(dir, 2)
        assertEquals(listOf("id-4", "id-3"), events.map { it.id })
    }

    @Test
    fun cap_dropsOldestBeyond200Events() {
        val dir = tempFolder.newFolder("audit")
        repeat(210) { i ->
            AuditLogStore.logToDirectory(dir, event("id-$i", "MATCH_LOCKED"))
        }

        val events = AuditLogStore.getEventsFromDirectory(dir, 1000)
        assertEquals(AuditLogStore.MAX_EVENTS, events.size)
        // Newest first: the last written event is first, and the 10
        // oldest (id-0..id-9) are gone.
        assertEquals("id-209", events.first().id)
        assertEquals("id-10", events.last().id)
        assertTrue(events.none { it.id == "id-0" })
    }

    @Test
    fun malformedLineIsSkippedNotFatal() {
        val dir = tempFolder.newFolder("audit")
        AuditLogStore.logToDirectory(dir, event("id-1", "MATCH_LOCKED"))
        File(dir, "events.jsonl").appendText("this is not json\n")
        AuditLogStore.logToDirectory(dir, event("id-2", "REJECTED_SPEAKER"))

        val events = AuditLogStore.getEventsFromDirectory(dir, 10)
        assertEquals(listOf("id-2", "id-1"), events.map { it.id })
    }

    @Test
    fun emptyDirectoryReturnsEmptyList() {
        val dir = tempFolder.newFolder("audit")
        assertTrue(AuditLogStore.getEventsFromDirectory(dir, 10).isEmpty())
    }
}
