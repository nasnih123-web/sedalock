package ir.sedalock.app.ml

// Unit tests for the pure Persian text helpers in PersianAsr.kt.
// Pure JVM (JUnit4): no android.* imports anywhere in the tested paths.
//
// NOTE: these tests could NOT be run here — this VM has no JVM, no
// Android SDK and no Gradle. They must be run with
//   ./gradlew testDebugUnitTest
// on a machine with the Android SDK. Expected values below were computed
// by hand from the backend formula (Counter-intersection F1) and
// cross-checked against the two real Phase-1 ASR cases.

import org.junit.Assert.assertEquals
import org.junit.Test

class PersianAsrTest {

    // --- The two REAL Phase-1 cases (backend test docstrings) ----------

    @Test
    fun `real case 1 - misheard challenge scores 0_222`() {
        // hyp: 4 tokens [زیتونی، یوز، شستو، پانچ]
        // ref: 5 tokens [زیتون، یوز، شصت، و، پنج]
        // overlap: only یوز -> F1 = 2*1 / (4+5) = 0.2222
        val sim = wordSimilarity("زیتونی یوز شستو پانچ", "زیتون یوز شصت و پنج")
        assertEquals(2.0 / 9.0, sim.toDouble(), 0.001)
    }

    @Test
    fun `real case 2 - one-letter error scores exactly 0_800`() {
        // hyp: 5 tokens, ref: 5 tokens, overlap 4 (شطر != شتر)
        // F1 = 2*4 / (5+5) = 0.800 — the gate passes (rejects only < 0.80).
        val sim = wordSimilarity("شطر گل چهل و پنج", "شتر گل چهل و پنج")
        assertEquals(0.8, sim.toDouble(), 0.001)
    }

    // --- Normalization ---------------------------------------------------

    @Test
    fun `identical phrases score 1`() {
        assertEquals(1.0, wordSimilarity("زیتون یوز شصت و پنج", "زیتون یوز شصت و پنج").toDouble(), 0.001)
    }

    @Test
    fun `arabic letter variants unify`() {
        assertEquals(1.0, wordSimilarity("كتاب يوسف", "کتاب یوسف").toDouble(), 0.001)
    }

    @Test
    fun `arabic teh marbuta unifies to heh`() {
        assertEquals(1.0, wordSimilarity("مدرسة", "مدرسه").toDouble(), 0.001)
    }

    @Test
    fun `zwnj is removed`() {
        assertEquals(1.0, wordSimilarity("می‌شود", "میشود").toDouble(), 0.001)
    }

    @Test
    fun `punctuation is removed`() {
        assertEquals(1.0, wordSimilarity("سلام، دنیا!", "سلام دنیا").toDouble(), 0.001)
    }

    @Test
    fun `underscore is removed`() {
        assertEquals(1.0, wordSimilarity("سلام_دنیا", "سلامدنیا").toDouble(), 0.001)
    }

    @Test
    fun `empty hypothesis scores 0`() {
        assertEquals(0.0, wordSimilarity("", "زیتون یوز").toDouble(), 0.0)
    }

    @Test
    fun `empty reference scores 0`() {
        assertEquals(0.0, wordSimilarity("زیتون یوز", "").toDouble(), 0.0)
    }

    @Test
    fun `completely different phrases score 0`() {
        assertEquals(0.0, wordSimilarity("سلام دنیا", "زیتون یوز").toDouble(), 0.0)
    }

    // --- Digits -> words ---------------------------------------------------

    @Test
    fun `persian digits become words`() {
        // "۶۵" -> "شصت و پنج": 3 tokens on both sides.
        assertEquals(1.0, wordSimilarity("۶۵", "شصت و پنج").toDouble(), 0.001)
    }

    @Test
    fun `ascii digits become words`() {
        assertEquals(1.0, wordSimilarity("عدد ۱۲", "عدد دوازده").toDouble(), 0.001)
    }

    @Test
    fun `persianNumberWords covers 0 to 99`() {
        assertEquals("صفر", persianNumberWords(0))
        assertEquals("پنج", persianNumberWords(5))
        assertEquals("دوازده", persianNumberWords(12))
        assertEquals("بیست", persianNumberWords(20))
        assertEquals("شصت و پنج", persianNumberWords(65))
        assertEquals("نود و نه", persianNumberWords(99))
    }

    @Test
    fun `persianNumberWords above 99 keeps digits`() {
        assertEquals("123", persianNumberWords(123))
    }

    // --- Counter (multiset) semantics ---------------------------------------

    @Test
    fun `repeated words count once per occurrence`() {
        // hyp [گل، گل، گل] vs ref [گل]: overlap 1 -> F1 = 2*1/(3+1) = 0.5
        assertEquals(0.5, wordSimilarity("گل گل گل", "گل").toDouble(), 0.001)
    }

    @Test
    fun `word order does not matter`() {
        assertEquals(
            1.0,
            wordSimilarity("پنج و چهل گل شتر", "شتر گل چهل و پنج").toDouble(),
            0.001,
        )
    }
}
