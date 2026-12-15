package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.LocalQaEntity
import com.example.data.local.boundedBookVolumeNumber
import com.example.data.local.buildTokenQueryForCategory
import com.example.data.local.normalizeBookVolume
import com.example.data.local.ordinalBookVolumeNumber
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.qa.QaEntry
import com.example.qa.QaRepository
import kotlinx.coroutines.runBlocking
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

// Round 34 Area C regression tests (written, not run
// here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound34Test {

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

    // F1: a darja ordinal beside the volume word no
    // longer steals the volume — volume-word-first
    // pairs win, and an ordinal completing a darja
    // phrase (عامہ اول) is the stage, not a volume.
    @Test
    fun darjaOrdinalDoesNotStealVolume() {
        val books = BookRepository(context, db)
        assertEquals(2, ordinalBookVolumeNumber("عامہ اول جلد دوم"))
        assertEquals(2, ordinalBookVolumeNumber("aama awwal jild doum"))
        assertEquals(1, ordinalBookVolumeNumber("خاصہ دوم جلد اول"))
        assertEquals(3, ordinalBookVolumeNumber("عالیہ اول حصہ سوم"))
        assertEquals(1, ordinalBookVolumeNumber("aalmiya doum jild awwal"))
        assertEquals(2, ordinalBookVolumeNumber("khasa awwal jild doum"))
        // Darja phrase + unnumbered volume word: no volume.
        assertNull(ordinalBookVolumeNumber("عامہ اول جلد"))
        assertNull(ordinalBookVolumeNumber("aama awwal jild"))
        assertNull(ordinalBookVolumeNumber("عامہ اول"))
        // Ordinal-first without a darja still parses.
        assertEquals(2, ordinalBookVolumeNumber("دوم جلد"))
        assertEquals(2, ordinalBookVolumeNumber("kitab doum jild"))

        // Query and stored sides agree.
        assertEquals(2, books.requestedVolume("نحو عامہ اول جلد دوم"))
        assertEquals(2, books.requestedVolume("nahw aama awwal jild doum"))
        assertEquals(2, boundedBookVolumeNumber("عامہ اول جلد دوم"))
        assertEquals(
            2,
            books.volumeNumber(
                BookEntry(title = "نحو عامہ اول جلد دوم")
            )
        )

        // Dedup: ordinal and digit spellings of the
        // same darja+volume share one key, both scripts.
        assertEquals(
            books.bookDedupKey(
                BookEntry(title = "نحو عامہ اول جلد دوم")
            ),
            books.bookDedupKey(
                BookEntry(title = "نحو عامہ اول جلد 2")
            )
        )
        assertEquals(
            books.bookDedupKey(
                BookEntry(title = "nahw aama awwal jild doum")
            ),
            books.bookDedupKey(
                BookEntry(title = "nahw aama awwal jild 2")
            )
        )
        // A different volume stays a different key.
        assertNotEquals(
            books.bookDedupKey(
                BookEntry(title = "نحو عامہ اول جلد دوم")
            ),
            books.bookDedupKey(
                BookEntry(title = "نحو عامہ اول جلد سوم")
            )
        )
    }

    // F2: Roman oblique plurals (hisse / jildon /
    // jildoun / hisson / hissoun) form set requests
    // like hissay/jilden, in every place the volume
    // words live.
    @Test
    fun obliquePluralSetRequests() {
        val books = BookRepository(context, db)
        assertTrue(books.isSetRequest("bahar shariat tamam hisse"))
        assertTrue(books.isSetRequest("bahar shariat tamam jildon"))
        assertTrue(books.isSetRequest("bahar shariat tamam jildoun"))
        assertTrue(books.isSetRequest("bahar shariat tamam hisson"))
        assertTrue(books.isSetRequest("bahar shariat tamam hissoun"))
        assertTrue(books.isSetRequest("bahar shariat saari jildon"))
        // No set word: not a set.
        assertFalse(books.isSetRequest("bahar shariat hisse"))
        assertFalse(books.isSetRequest("bahar shariat jildon 2"))

        assertEquals(3, books.firstVolumesCount("3 hisse"))
        assertEquals(3, books.firstVolumesCount("3 jildon"))
        assertEquals(3, books.firstVolumesCount("3 hissoun"))
        assertEquals(3, books.firstVolumesCount("pehli 3 jildoun"))
        assertEquals(3, books.firstVolumesCount("pehli 3 hisson"))
        // Plural after pehli is all volumes, not first-only.
        assertNull(books.firstVolumesCount("pehli hisse"))
        assertNull(books.firstVolumesCount("pehli jildon"))

        // Set words leave the search tokens.
        assertEquals(
            listOf("bahar", "shariat"),
            books.tokenize("bahar shariat tamam hisse")
        )
        assertEquals(
            listOf("bahar", "shariat"),
            books.tokenize("bahar shariat tamam jildon")
        )

        // nameWordCount: oblique plurals are volume
        // words, not name words — the exact-name tie
        // breaks for the entry carrying them.
        val exact = BookEntry(
            id = "exact", title = "Bahar hisse jildon",
            bookName = "Bahar hisse jildon",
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

    // F3: a bare ordinal in the volume FIELD is that
    // volume; titles/queries keep the darja guard.
    @Test
    fun bareOrdinalVolumeFieldParses() {
        val books = BookRepository(context, db)
        assertEquals(2, boundedBookVolumeNumber("دوم"))
        assertEquals(2, boundedBookVolumeNumber("doum"))
        assertEquals(1, boundedBookVolumeNumber("اول"))
        assertEquals(1, boundedBookVolumeNumber("awwal"))
        assertEquals("2", normalizeBookVolume("دوم"))
        assertEquals("2", normalizeBookVolume("doum"))

        val second = BookEntry(
            id = "v2", title = "رسائل رضویہ", volume = "دوم"
        )
        val first = BookEntry(
            id = "v1", title = "رسائل رضویہ", volume = "اول"
        )
        assertEquals(2, books.volumeNumber(second))
        assertEquals(
            listOf("v1", "v2"),
            books.orderSet(listOf(second, first), null)
                .map { it.id }
        )

        // Guards intact: a two-word darja field is a
        // label, a bare ordinal title/query is no volume.
        assertNull(boundedBookVolumeNumber("عامہ اول"))
        assertEquals("عامہ اول", normalizeBookVolume("عامہ اول"))
        assertNull(books.requestedVolume("doum"))
        assertNull(books.requestedVolume("عامہ اول"))
        assertNull(
            books.volumeNumber(BookEntry(title = "رسائل دوم"))
        )
    }

    // F4: fazilaat/durod are generic raw forms like
    // fazilat/durood — the exact-title floor accepts
    // them against the general entry, without
    // reopening the collision flood.
    @Test
    fun fazilaatDurodGenericSpellings() {
        val repo = QaRepository(context, db)
        fun entry(
            id: String,
            title: String,
            norm: List<String>,
            category: String = "General"
        ) = QaEntry(
            id = id, question = title, answer = "A",
            title = title, category = category,
            keywordsNorm = norm
        )
        fun search(
            entries: List<QaEntry>,
            query: String
        ) = repo.scoreQaEntries(
            entries, repo.tokenize(query), repo.rawQueryTokens(query)
        ).map { it.first.id }

        val general = entry(
            "general", "Durood Pak ki fazilat",
            listOf("drd", "pk", "fzlt")
        )
        assertEquals(
            listOf("general"),
            search(listOf(general), "durood fazilaat")
        )
        assertEquals(
            listOf("general"),
            search(listOf(general), "durod fazilat")
        )
        assertEquals(
            listOf("general"),
            search(listOf(general), "durod fazilaat")
        )
        // Collision word still refused.
        assertEquals(
            emptyList<String>(),
            search(listOf(general), "dard fazilaat")
        )
        // A specific entry does not flood in.
        val taj = entry(
            "taj", "Durood e Taj",
            listOf("drd", "tj"),
            LocalDataSync.DUROOD_CATEGORY
        )
        assertEquals(
            emptyList<String>(),
            search(listOf(taj), "durood fazilaat")
        )
    }

    // F5: category matches ignore case (and trim) —
    // legacy "durood"/"DUROOD" rows are preserved,
    // counted, fetched and deleted like "Durood".
    @Test
    fun categoryDaoIgnoresCase() = runBlocking {
        db.localQaDao().insertAll(
            listOf(
                LocalQaEntity(
                    id = "d1", question = "Q1", answer = "A",
                    category = "durood",
                    keywordsNormText = " drd khwb "
                ),
                LocalQaEntity(
                    id = "d2", question = "Q2", answer = "A",
                    category = "DUROOD",
                    keywordsNormText = " drd khwb "
                ),
                LocalQaEntity(
                    id = "d3", question = "Q3", answer = "A",
                    category = " Durood ",
                    keywordsNormText = " drd khwb "
                ),
                LocalQaEntity(
                    id = "g1", question = "Q4", answer = "A",
                    category = "General",
                    keywordsNormText = " drd khwb "
                )
            )
        )
        assertEquals(
            setOf("d1", "d2", "d3"),
            db.localQaDao()
                .getByCategory(LocalDataSync.DUROOD_CATEGORY)
                .map { it.id }.toSet()
        )
        assertEquals(
            3,
            db.localQaDao()
                .countByCategory(LocalDataSync.DUROOD_CATEGORY)
        )
        assertEquals(
            1,
            db.localQaDao()
                .countExcludingCategory(LocalDataSync.DUROOD_CATEGORY)
        )
        // The raw category-scoped token fetch too.
        assertEquals(
            setOf("d1", "d2", "d3"),
            db.localQaDao().searchByTokens(
                buildTokenQueryForCategory(
                    "local_qa", "keywordsNormText",
                    LocalDataSync.DUROOD_CATEGORY,
                    listOf("khwb"), 30
                )
            ).map { it.id }.toSet()
        )
        // Delete removes every case variant, keeps Q&As.
        db.localQaDao()
            .deleteByCategory(LocalDataSync.DUROOD_CATEGORY)
        assertEquals(
            0,
            db.localQaDao()
                .countByCategory(LocalDataSync.DUROOD_CATEGORY)
        )
        assertEquals(1, db.localQaDao().count())
    }
}
