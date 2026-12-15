package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.LocalQaEntity
import com.example.data.local.boundedBookVolumeNumber
import com.example.data.local.combinedBookVolumeNumbers
import com.example.data.local.normalizeBookVolume
import com.example.data.local.ordinalBookVolumeNumber
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.QaEntry
import com.example.qa.QaRepository
import com.example.ui.components.bookVolumeLabel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 35 Area C regression tests (written, not run
// here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound35Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    // F1: a padded " Durood " category is visible to
    // the Kotlin compares, like the DAO's LOWER(TRIM())
    // — the single-fazilat floor keeps it, its answer
    // words derive into keywordsNorm, and preserve
    // re-stores it trimmed.
    @Test
    fun paddedCategoryIsDuroodEverywhere() {
        val repo = QaRepository(context, db)
        val durood = QaEntry(
            id = "d1",
            question = "Durood-e-Taj",
            answer = "khwab mein ziyarat",
            title = "Durood-e-Taj",
            category = " Durood ",
            keywordsNorm = listOf("khwb", "drd", "tj")
        )
        val scored = repo.scoreQaEntries(
            listOf(durood), repo.tokenize("khwab wala")
        )
        assertEquals(listOf("d1"), scored.map { it.first.id })

        val entity = LocalQaEntity(
            id = "d1",
            question = "Durood-e-Taj",
            answer = "khwab mein ziyarat",
            title = "Durood-e-Taj",
            category = " Durood "
        )
        val entry = entity.toQaEntry()
        assertEquals("Durood", entry.category)
        assertTrue("khwb" in entry.keywordsNorm)

        val restored = LocalQaEntity.fromQaEntry(durood)
        assertEquals("Durood", restored.category)
        assertTrue(" khwb " in restored.keywordsNormText)
    }

    // F2: جلدوں joins حصوں at every volume-word site —
    // stopwords, set request, reversed count, name
    // words.
    @Test
    fun urduObliquePluralJildon() {
        val books = BookRepository(context, db)
        assertEquals(
            listOf("بہار", "شریعت"),
            books.tokenize("بہار شریعت تمام جلدوں")
        )
        assertTrue(books.isSetRequest("بہار شریعت تمام جلدوں"))
        assertEquals(3, books.firstVolumesCount("تمام 3 جلدوں"))
        assertEquals(3, books.firstVolumesCount("3 جلدوں"))
        // Plural after پہلی is all volumes, not first-only.
        assertNull(books.firstVolumesCount("پہلی جلدوں"))

        // nameWordCount: جلدیں/جلدوں are volume words,
        // not name words.
        val exact = BookEntry(
            id = "exact", title = "Bahar جلدوں جلدیں",
            bookName = "Bahar جلدوں جلدیں",
            driveUrl = "https://example.com/a",
            keywords = listOf("bahar")
        )
        val longer = BookEntry(
            id = "longer", title = "Bahar Shariat",
            bookName = "Bahar Shariat",
            driveUrl = "https://example.com/b",
            keywords = listOf("bahar")
        )
        assertEquals(
            listOf("exact", "longer"),
            books.scoreEntries(
                listOf(longer, exact), listOf("bahar"), null
            ).map { it.first.id }
        )
    }

    // F3: المجلد / الجزء / جزء parse as volume words
    // beside an ordinal or a number — stored, title,
    // query and dedup — while a generic جزء with no
    // number/ordinal stays no volume.
    @Test
    fun arabicVolumeWordsParse() {
        val books = BookRepository(context, db)
        assertEquals(
            1, ordinalBookVolumeNumber("سنن النسائي المجلد الأول")
        )
        assertEquals(
            2, ordinalBookVolumeNumber("صحيح مسلم الجزء الثاني")
        )
        assertEquals(
            2, ordinalBookVolumeNumber("علم المنطق جزء ثاني")
        )
        assertEquals(2, ordinalBookVolumeNumber("مجلد دوم"))

        assertEquals(2, boundedBookVolumeNumber("الجزء 2"))
        assertEquals(3, boundedBookVolumeNumber("المجلد 3"))
        assertEquals(4, boundedBookVolumeNumber("جزء 4"))
        assertEquals("2", normalizeBookVolume("الجزء الثاني"))

        assertEquals(
            1,
            books.volumeNumber(
                BookEntry(title = "سنن النسائي المجلد الأول")
            )
        )
        assertEquals(
            2,
            books.volumeNumber(
                BookEntry(title = "صحيح مسلم الجزء الثاني")
            )
        )
        assertEquals(2, books.requestedVolume("المجلد 2"))
        assertEquals(2, books.requestedVolume("الجزء الثاني"))
        assertEquals(2, books.requestedVolume("2 الجزء"))

        // Dedup: ordinal and digit spellings share a key.
        assertEquals(
            books.bookDedupKey(
                BookEntry(title = "سنن النسائي المجلد الأول")
            ),
            books.bookDedupKey(
                BookEntry(title = "سنن النسائي المجلد 1")
            )
        )
        assertEquals(
            books.bookDedupKey(
                BookEntry(title = "صحيح مسلم الجزء الثاني")
            ),
            books.bookDedupKey(
                BookEntry(title = "صحيح مسلم الجزء 2")
            )
        )
        assertNotEquals(
            books.bookDedupKey(
                BookEntry(title = "صحيح مسلم الجزء الثاني")
            ),
            books.bookDedupKey(
                BookEntry(title = "صحيح مسلم الجزء الثالث")
            )
        )

        // Generic جزء guard: no ordinal/number beside
        // it, no volume.
        assertNull(ordinalBookVolumeNumber("جزء من الكتاب"))
        assertNull(boundedBookVolumeNumber("جزء"))
        assertNull(books.requestedVolume("جزء من الكتاب"))
    }

    // F4: a combined/range volume is a label naming
    // several volumes — no single volumeNumber, the
    // original text preserved and shown whole, and
    // the filter matches any of its numbers (slash =
    // exactly those; one hyphen/تا range = all
    // between; mixed/decimal = unnumbered).
    @Test
    fun combinedVolumeIsLabelNotFirstNumber() {
        val books = BookRepository(context, db)
        assertNull(boundedBookVolumeNumber("3/4"))
        assertNull(boundedBookVolumeNumber("Jild 3/4"))
        assertNull(boundedBookVolumeNumber("جلد 5/6/7"))
        assertNull(boundedBookVolumeNumber("1-8"))
        assertNull(boundedBookVolumeNumber("01 تا 08"))

        assertEquals(
            setOf(3, 4), combinedBookVolumeNumbers("3/4")
        )
        assertEquals(
            setOf(5, 6, 7),
            combinedBookVolumeNumbers("جلد 5/6/7")
        )
        assertEquals(
            (1..8).toSet(), combinedBookVolumeNumbers("1-8")
        )
        assertEquals(
            (1..8).toSet(),
            combinedBookVolumeNumbers("01 تا 08")
        )
        // Slash names exactly its volumes, not between.
        assertEquals(
            setOf(3, 5), combinedBookVolumeNumbers("3/5")
        )
        assertEquals(
            emptySet<Int>(), combinedBookVolumeNumbers("3-5/7")
        )
        assertEquals(
            emptySet<Int>(), combinedBookVolumeNumbers("2.5/3")
        )

        // Import/read preserves the original text.
        assertEquals("3/4", normalizeBookVolume("3/4"))
        assertEquals(
            "جلد 5/6/7", normalizeBookVolume("جلد 5/6/7")
        )
        assertEquals(
            "01 تا 08", normalizeBookVolume("01 تا 08")
        )

        // The card shows the whole combined label.
        assertEquals(
            "Jild 3/4",
            bookVolumeLabel(BookEntry(volume = "3/4"))
        )
        assertEquals(
            "Jild 5/6/7",
            bookVolumeLabel(BookEntry(volume = "جلد 5/6/7"))
        )
        assertEquals(
            "Jild 01 تا 08",
            bookVolumeLabel(BookEntry(volume = "01 تا 08"))
        )

        // No single volume, even with a title number.
        val combined = BookEntry(
            id = "c", title = "کتاب جلد 3", volume = "3/4"
        )
        assertNull(books.volumeNumber(combined))
        assertEquals(setOf(3, 4), books.volumeNumbers(combined))
        val titleCombined = BookEntry(
            id = "t", title = "کتاب جلد 3/4"
        )
        assertNull(books.volumeNumber(titleCombined))
        assertEquals(
            setOf(3, 4), books.volumeNumbers(titleCombined)
        )

        // The filter keeps it for ANY of its numbers.
        val single = BookEntry(
            id = "s", title = "کتاب", volume = "5"
        )
        val entries = listOf(combined, single)
        assertEquals(
            listOf("c"),
            books.filterToVolume(entries, 4).map { it.id }
        )
        assertEquals(
            listOf("c"),
            books.filterToVolume(entries, 3).map { it.id }
        )
        assertEquals(
            listOf("s"),
            books.filterToVolume(entries, 5).map { it.id }
        )

        // A set sorts it at its first volume.
        val second = BookEntry(
            id = "v2", title = "کتاب", volume = "2"
        )
        assertEquals(
            listOf("v2", "c", "s"),
            books.orderSet(listOf(single, combined, second), null)
                .map { it.id }
        )

        // Dedup keys on all its numbers.
        assertNotEquals(
            books.bookDedupKey(
                BookEntry(title = "کتاب جلد 3/4")
            ),
            books.bookDedupKey(
                BookEntry(title = "کتاب جلد 3")
            )
        )
        assertEquals(
            books.bookDedupKey(
                BookEntry(title = "کتاب جلد 3/4")
            ),
            books.bookDedupKey(
                BookEntry(title = "کتاب", volume = "3/4")
            )
        )
    }

    // F5: a stored non-canonical darja/yearUr parses
    // through parseDarja as a fallback source.
    @Test
    fun storedNonCanonicalDarjaParses() {
        val books = BookRepository(context, db)
        assertTrue(
            books.entryDarjaMatches(
                BookEntry(title = "Hidayah", darja = "Sadisa"),
                "عالیہ دوم"
            )
        )
        assertFalse(
            books.entryDarjaMatches(
                BookEntry(title = "Hidayah", darja = "Sadisa"),
                "عامہ اول"
            )
        )
        assertTrue(
            books.entryDarjaMatches(
                BookEntry(title = "Hidayah", darja = "Aama Awwal"),
                "عامہ اول"
            )
        )
        assertTrue(
            books.entryDarjaMatches(
                BookEntry(title = "Hidayah", darja = "عامه اول"),
                "عامہ اول"
            )
        )
        assertTrue(
            books.entryDarjaMatches(
                BookEntry(title = "Hidayah", yearUr = "Sadisa"),
                "عالیہ دوم"
            )
        )
        assertTrue(
            books.entryDarjaMatches(
                BookEntry(title = "Hidayah", yearUr = "عامه اول"),
                "عامہ اول"
            )
        )
        // A canonical stored darja still decides.
        assertFalse(
            books.entryDarjaMatches(
                BookEntry(
                    title = "Hidayah",
                    darja = "عامہ اول",
                    yearUr = "عالیہ دوم"
                ),
                "عالیہ دوم"
            )
        )
        // Owner-decision stages are not invented.
        assertFalse(
            books.entryDarjaMatches(
                BookEntry(title = "Hidayah", darja = "ابتدائیہ"),
                "عامہ اول"
            )
        )
    }

    // F6: "dom" is volume 2 like doum — query, field,
    // title and dedup.
    @Test
    fun domOrdinalParses() {
        val books = BookRepository(context, db)
        assertEquals(2, ordinalBookVolumeNumber("jild dom"))
        assertEquals(2, boundedBookVolumeNumber("dom"))
        assertEquals("2", normalizeBookVolume("dom"))
        assertEquals(2, books.requestedVolume("jild dom"))
        assertEquals(
            2,
            books.volumeNumber(BookEntry(title = "Bahar jild dom"))
        )
        assertEquals(
            books.bookDedupKey(BookEntry(title = "Bahar jild dom")),
            books.bookDedupKey(BookEntry(title = "Bahar jild 2"))
        )
    }
}
