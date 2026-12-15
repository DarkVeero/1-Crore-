package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.AppDatabase
import com.example.data.local.LocalQaEntity
import com.example.qa.QaRepository
import com.google.firebase.FirebaseApp
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 25 Area C regression tests.
// P3: the topic list ("More on this topic") dropped sibling
// rows whose only query hit was in questionAr/questionEn —
// QaTopicRow did not carry those fields and topicRowHits
// never judged them, though the main scorer does. An Arabic
// or English query therefore kept the open entry (forced by
// currentId) and lost its on-topic siblings.
@RunWith(RobolectricTestRunner::class)
class AreaCRound25Test {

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

    // P3: Arabic and English topic queries keep siblings that
    // hit only through questionAr / questionEn; the off-topic
    // sibling still drops, and the fields ride on the row.
    @Test
    fun topicListKeepsArabicAndEnglishQuestionSiblings() {
        val book = "Test Book"
        runBlocking {
            db.localQaDao().insertAll(
                listOf(
                    // The open entry: found by both queries.
                    LocalQaEntity(
                        id = "q_1", bookName = book, answer = "A",
                        question = "Namaz ka hukum",
                        questionUr = "نماز کا حکم",
                        questionEn = "Ruling of prayer",
                        questionAr = "ما حكم الصلاة؟",
                        title = "نماز"
                    ),
                    // Sibling: Arabic hit only (حكم in
                    // questionAr); no English/Urdu/Roman hit.
                    LocalQaEntity(
                        id = "q_2", bookName = book, answer = "A",
                        question = "Roze ka masla",
                        questionUr = "روزے کا مسئلہ",
                        questionEn = "Question about zakat",
                        questionAr = "حكم الصوم",
                        title = "روزہ"
                    ),
                    // Sibling: English hit only (ruling in
                    // questionEn); no Arabic/Urdu/Roman hit.
                    LocalQaEntity(
                        id = "q_3", bookName = book, answer = "A",
                        question = "Ramzan ka sawal",
                        questionUr = "رمضان کا سوال",
                        questionEn = "Ruling of fasting",
                        questionAr = "صيام رمضان",
                        title = "رمضان"
                    ),
                    // Off-topic for both queries.
                    LocalQaEntity(
                        id = "q_4", bookName = book, answer = "A",
                        question = "Hajj ka sawal",
                        questionUr = "حج کا سوال",
                        questionEn = "Pilgrimage question",
                        questionAr = "أحكام الحج",
                        title = "حج"
                    )
                )
            )
        }
        val repo = QaRepository(context, db)

        // No currentId force-keep: inclusion is by hits alone.
        val arabic = runBlocking {
            repo.getQuestionsByBook(book, "ما حكم الصلاة")
        }
        assertEquals(listOf("q_1", "q_2"), arabic.map { it.id })
        // The fields ride on the mapped row itself.
        assertEquals("حكم الصوم", arabic[1].questionAr)
        assertEquals("Question about zakat", arabic[1].questionEn)

        val english = runBlocking {
            repo.getQuestionsByBook(book, "ruling of prayer")
        }
        assertEquals(listOf("q_1", "q_3"), english.map { it.id })
        assertEquals("Ruling of fasting", english[1].questionEn)
        assertEquals("صيام رمضان", english[1].questionAr)
    }
}
