package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.keywordsToText
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.google.firebase.FirebaseApp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 22 Area C regression tests.
@RunWith(RobolectricTestRunner::class)
class AreaCRound22Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun entry(id: String, keyword: String) = BookEntry(
        id = id, title = "قطبی پیپر 2023", type = "past_paper",
        driveUrl = "https://example.com/p",
        keywords = listOf(keyword)
    )

    // P3: a separator-joined year keyword expands in the
    // fetch text and scores as its parts — before, only
    // the whole sat in keywordsText (whole-word LIKE for
    // " 2023 " / " پیپر " missed), the scorer judged the
    // whole zero, yet containsCalendarYear accepted the
    // same keyword for the year filter.
    @Test
    fun separatorYearExpandsInFetchTextAndScorer() {
        val books = BookRepository(context, db)
        for (keyword in listOf(
            "پیپر-2023", "پیپر،2023", "(پیپر)2023", "پیپر_2023",
            "Paper-2023", "پیپر-۲۰۲۳", "(2023)"
        )) {
            assertTrue(
                keyword, books.containsCalendarYear(keyword, 2023)
            )
            val text = keywordsToText(listOf(keyword))
            assertTrue("$keyword -> $text", " 2023 " in text)
            if ("پیپر" in keyword) {
                assertTrue("$keyword -> $text", " پیپر " in text)
            }
            val byYear = books.scoreEntries(
                listOf(entry("b1", keyword)), listOf("2023"),
                requested = null
            )
            assertEquals(keyword, 1, byYear.size)
            assertEquals(keyword, 1, byYear[0].second)
        }
        for (keyword in listOf(
            "پیپر-2023", "پیپر،2023", "(پیپر)2023", "پیپر_2023"
        )) {
            val byBoth = books.scoreEntries(
                listOf(entry("b1", keyword)),
                listOf("پیپر", "2023"),
                requested = null
            )
            assertEquals(keyword, 2, byBoth[0].second)
        }
        // The whole separator form stays in the fetch text.
        assertTrue(
            " پیپر-2023 " in keywordsToText(listOf("پیپر-2023"))
        )
        // Entity write carries the parts too.
        val entity = LocalBookEntity.fromBookEntry(
            entry("b2", "پیپر_2023")
        )
        assertTrue(" پیپر " in entity.keywordsText)
        assertTrue(" 2023 " in entity.keywordsText)
        // A repeated year counts once (distinct parts).
        val repeated = books.scoreEntries(
            listOf(entry("b3", "2023-2023")), listOf("2023"),
            requested = null
        )
        assertEquals(1, repeated[0].second)
    }

    // P3: one phrase policy however it was joined — the
    // space-joined year phrase scores its parts exactly
    // like the separator/glued forms (its fetch text
    // already exposes every part, so it is unchanged).
    @Test
    fun yearPhraseScoresPartsHoweverJoined() {
        val books = BookRepository(context, db)
        assertEquals(
            " قطبی پیپر 2023 ",
            keywordsToText(listOf("قطبی پیپر 2023"))
        )
        val separatorPhrase =
            keywordsToText(listOf("قطبی پیپر-2023"))
        assertTrue(" قطبی " in separatorPhrase)
        assertTrue(" پیپر " in separatorPhrase)
        assertTrue(" 2023 " in separatorPhrase)
        for (keyword in listOf(
            "قطبی پیپر 2023", "قطبی پیپر-2023",
            "قطبی-پیپر-2023", "قطبی (پیپر2023)،"
        )) {
            val scored = books.scoreEntries(
                listOf(entry("b1", keyword)),
                listOf("قطبی", "پیپر", "2023"),
                requested = null
            )
            assertEquals(keyword, 3, scored[0].second)
        }
    }

    // P3: no year word, no expansion — hyphenated names
    // and longer/Latin-glued numbers keep fetching and
    // scoring exactly as before (codes, not years).
    @Test
    fun noYearKeywordNeverExpands() {
        val books = BookRepository(context, db)
        assertEquals(
            " faizan-e-madina ",
            keywordsToText(listOf("faizan-e-madina"))
        )
        assertEquals(
            " پیپر-12023 ", keywordsToText(listOf("پیپر-12023"))
        )
        assertEquals(
            " پیپر-20230 ", keywordsToText(listOf("پیپر-20230"))
        )
        assertEquals(
            " paper2023 ", keywordsToText(listOf("paper2023"))
        )
        // The hyphenated name still scores as one keyword,
        // never as its separator parts.
        val byWhole = books.scoreEntries(
            listOf(entry("b1", "faizan-e-madina")),
            listOf("faizan-e-madina"),
            requested = null
        )
        assertEquals(1, byWhole[0].second)
        val byParts = books.scoreEntries(
            listOf(entry("b1", "faizan-e-madina")),
            listOf("faizan", "madina"),
            requested = null
        )
        assertEquals(1, byParts[0].second)
        assertTrue(
            books.scoreEntries(
                listOf(entry("b1", "faizan-e-madina")),
                listOf("madina"),
                requested = null
            ).isEmpty()
        )
        // A longer number is not the year, in any joining.
        for (keyword in listOf(
            "پیپر-12023", "پیپر-20230", "paper2023"
        )) {
            assertTrue(
                keyword,
                books.scoreEntries(
                    listOf(entry("b2", keyword)),
                    listOf("2023"),
                    requested = null
                ).isEmpty()
            )
        }
    }
}
