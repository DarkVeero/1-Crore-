package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.LocalQaEntity
import com.example.data.local.normalizeKeywords
import com.example.data.local.normalizeSearchToken
import com.example.data.local.stripArabicDiacritics
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.qa.QaConfig
import com.example.qa.QaEntry
import com.example.qa.QaRepository
import com.example.ui.components.QaAnswerLang
import com.example.ui.components.clampConfiguredAnswerLang
import com.example.ui.components.configuredAnswerLangs
import com.google.firebase.FirebaseApp
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 24 Area C regression tests.
// P2: Arabic Ask fetch (titleAr/questionAr derivation,
// Arabic/Urdu variant fold, Arabic stopwords) and
// P3: QaConfig language clamp on auto-detect.
// Structural: the dialog wiring itself (Compose state) —
// the pure clamp it calls is asserted directly below.
@RunWith(RobolectricTestRunner::class)
class AreaCRound24Test {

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

    // P2: ما حكم الصلاة finds the stored Arabic answer
    // offline — import derivation carries titleAr/questionAr
    // into the fetch text (folded), ما is a stopword, and
    // the display strings keep their original letters.
    @Test
    fun arabicAskFindsStoredArabicAnswerOffline() {
        val rows = LocalDataSync.parseQaArray(
            JSONArray(
                """[{"id":"ar1","question":"Namaz ka hukum",""" +
                    """"answer":"جواب","answerAr":"الجواب بالعربية",""" +
                    """"questionAr":"ما حكم الصلاة؟",""" +
                    """"title":"نماز کا حکم","titleAr":"حكم الصلاة",""" +
                    """"keywords":[]}]"""
            )
        )
        assertEquals(1, rows.size)
        // Fetch text: folded Arabic words are whole words.
        assertTrue(rows[0].keywordsNormText.contains(" حکم "))
        assertTrue(rows[0].keywordsNormText.contains(" الصلاہ "))
        // Display untouched.
        assertEquals("حكم الصلاة", rows[0].titleAr)
        assertEquals("ما حكم الصلاة؟", rows[0].questionAr)

        val repo = QaRepository(context, db)
        // ما drops as a stopword; ك/ة fold to ک/ہ.
        assertEquals(
            listOf("حکم", "الصلاہ"),
            repo.tokenize("ما حكم الصلاة")
        )
        assertEquals(
            listOf("الصلاہ"),
            repo.tokenize("هل في من على كيف الصلاة")
        )

        runBlocking { db.localQaDao().insertAll(rows) }
        val outcome = runBlocking {
            repo.searchKeyword("ما حكم الصلاة")
        }
        assertEquals(listOf("ar1"), outcome.entries.map { it.id })
        assertEquals("الجواب بالعربية", outcome.entries[0].answerAr)
        // The ه-typed variant meets the ة stored form.
        val variant = runBlocking {
            repo.searchKeyword("كيف حكم الصلاه")
        }
        assertEquals(listOf("ar1"), variant.entries.map { it.id })
    }

    // P2: one shared variant fold for every search path —
    // ك/ک ي/ی ه/ہ ة/ۃ ى أ/إ/آ, number words included.
    @Test
    fun arabicUrduVariantsFoldInSharedNormalization() {
        assertEquals("کیہہیاااہ", stripArabicDiacritics("كيهةىأإآۃ"))
        assertEquals(
            listOf("کتاب"),
            normalizeKeywords(listOf("كتاب", "کتاب"))
        )
        // آ folds to ا on the query side; the number-word
        // key folds with it, so آٹھ still means 8.
        assertEquals("8", normalizeSearchToken("آٹھ"))
        assertEquals("8", normalizeSearchToken("اٹھ"))
        // Book side shares the fold (and its stopwords):
        // كتاب is dropped, الهداية folds to الہدایہ.
        val books = BookRepository(context, db)
        assertEquals(listOf("الہدایہ"), books.tokenize("كتاب الهداية"))
    }

    // P2: rows already on the phone score on the Arabic
    // title/question on READ (their fetch text refreshes on
    // the next data-file import), and the scorer's own
    // no-keywords fallback carries the Arabic pair too.
    @Test
    fun existingRowsScoreArabicOnReadAndScorerFallback() {
        val oldRow = LocalQaEntity(
            id = "old1",
            question = "Namaz ka hukum",
            answer = "جواب",
            answerAr = "الجواب بالعربية",
            questionAr = "ما حكم الصلاة؟",
            titleAr = "حكم الصلاة",
            keywordsNormJson = "[]",
            keywordsNormText = " namaz ",
            keywordsJson = "[]",
            keywordsText = ""
        )
        val read = oldRow.toQaEntry()
        assertTrue("حکم" in read.keywordsNorm)
        assertTrue("الصلاہ" in read.keywordsNorm)
        assertEquals("حكم الصلاة", read.titleAr)

        val repo = QaRepository(context, db)
        val tokens = repo.tokenize("ما حكم الصلاة")
        val scored = repo.scoreQaEntries(
            listOf(read), tokens, repo.rawQueryTokens("ما حكم الصلاة")
        )
        assertEquals(listOf("old1"), scored.map { it.first.id })

        // No keywords at all: the fallback is title/question
        // words in every language, Arabic included.
        val bare = QaEntry(
            id = "bare1",
            question = "Namaz ka hukum",
            answer = "جواب",
            answerAr = "الجواب بالعربية",
            questionAr = "ما حكم الصلاة؟",
            titleAr = "حكم الصلاة"
        )
        val bareScored = repo.scoreQaEntries(
            listOf(bare), tokens, repo.rawQueryTokens("ما حكم الصلاة")
        )
        assertEquals(listOf("bare1"), bareScored.map { it.first.id })

        // Entity write derives the Arabic fetch words too.
        val written = LocalQaEntity.fromQaEntry(bare)
        assertTrue(written.keywordsNormText.contains(" حکم "))
        assertTrue(written.keywordsNormText.contains(" الصلاہ "))
    }

    // P3: auto-detect clamps to qa_config.languages — a
    // removed language falls back to the first configured
    // one instead of becoming the answer language anyway.
    @Test
    fun autoDetectClampsToConfiguredLanguages() {
        val urduOnly = QaConfig(languages = listOf("ur"))
        assertEquals(
            QaAnswerLang.URDU,
            clampConfiguredAnswerLang(QaAnswerLang.ARABIC, urduOnly)
        )
        assertEquals(
            QaAnswerLang.URDU,
            clampConfiguredAnswerLang(QaAnswerLang.ENGLISH, urduOnly)
        )

        val englishArabic = QaConfig(languages = listOf("en", "ar"))
        assertEquals(
            QaAnswerLang.ARABIC,
            clampConfiguredAnswerLang(QaAnswerLang.ARABIC, englishArabic)
        )
        // Urdu removed: first configured (English) wins.
        assertEquals(
            QaAnswerLang.ENGLISH,
            clampConfiguredAnswerLang(QaAnswerLang.URDU, englishArabic)
        )

        // Unknown codes ignored beside a known one.
        // Round 43 Area C: an xx-only restriction
        // fails CLOSED (R42 F5) — empty configured
        // list, and the clamp falls to Urdu, never
        // back to all three / the detected Arabic.
        assertEquals(
            listOf(QaAnswerLang.ARABIC),
            configuredAnswerLangs(QaConfig(languages = listOf("xx", "ar")))
        )
        assertEquals(
            emptyList<QaAnswerLang>(),
            configuredAnswerLangs(
                QaConfig(languages = listOf("xx"))
            )
        )
        assertEquals(
            QaAnswerLang.URDU,
            clampConfiguredAnswerLang(
                QaAnswerLang.ARABIC,
                QaConfig(languages = listOf("xx"))
            )
        )
    }
}
