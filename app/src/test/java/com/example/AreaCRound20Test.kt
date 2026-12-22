package com.example

import android.app.NotificationManager
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAudienceContext
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementNotificationHelper
import com.example.announcements.AnnouncementScheduleStore
import com.example.data.DuroodRepository
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.deriveKeywordsNorm
import com.example.data.local.keywordsToText
import com.example.data.local.mergeKeywordsNorm
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.qa.QaEntry
import com.example.qa.QaRepository
import com.example.qa.containsWordTrigger
import com.example.qa.isBookRequest
import com.example.qa.isQuestionText
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

// Round 20 Area C regression tests.
// Structural (not directly testable here): the retry
// post-write re-read itself and the FCM gate's
// audience re-resolution (network / banner-download
// driven — their pure judgements and the expiry
// straddle are asserted below).
@RunWith(RobolectricTestRunner::class)
class AreaCRound20Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()
    private val day = 24L * 60L * 60L * 1000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        AnnouncementFrequencyStore.resetForTest(context)
        AnnouncementScheduleStore.resetForTest(context)
        AnnouncementHistoryStore.resetForTest(context)
        WidgetAndFloatingBridge.setActiveUserId(context, "u_a")
        // POST_NOTIFICATIONS is denied by default at
        // SDK 33+ in Robolectric; without the grant
        // canDeliverNotification() refuses every tray
        // post and the live controls below can never
        // post (Round 1/2 tests grant it the same way).
        Shadows.shadowOf(context as android.app.Application)
            .grantPermissions(
                android.Manifest.permission.POST_NOTIFICATIONS
            )
    }

    @After
    fun tearDown() {
        WidgetAndFloatingBridge.setActiveUserId(context, "u_a")
        db.close()
    }

    private fun trayNotifications() =
        Shadows.shadowOf(
            context.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
        ).allNotifications

    // P3-1: genericity is judged on the RAW token, not the
    // skeleton. islam / aslam / salim (slm, like salam),
    // dard (drd, like durood) and fazal (fzl, like fazail)
    // are real words and answer; the generic raw forms
    // themselves still flood nobody.
    @Test
    fun genericSkeletonCollisionsJudgedOnRawToken() {
        val repo = QaRepository(context, db)
        fun qa(
            id: String,
            question: String,
            keyword: String,
            norm: String
        ) = QaEntry(
            id = id, question = question, answer = "A",
            title = question,
            keywords = listOf(keyword),
            keywordsNorm = listOf(norm)
        )
        fun durood(id: String, name: String) = QaEntry(
            id = id, question = name, answer = "A", title = name,
            category = LocalDataSync.DUROOD_CATEGORY,
            keywords = listOf("durood", "fazilat", "salam", "fazail"),
            keywordsNorm = listOf("drd", "fzlt", "slm", "fzl", "khwb")
        )
        val entries = listOf(
            qa("islam", "Islam kya hai", "islam", "slm"),
            qa("aslam", "Aslam ka masla", "aslam", "slm"),
            qa("salim", "Salim ka masla", "salim", "slm"),
            qa("dard", "Dard ka ilaj", "dard", "drd"),
            qa("fazal", "Fazal ka matlab", "fazal", "fzl"),
            durood("d1", "Durood-e-Taj"),
            durood("d2", "Durood-e-Shifa")
        )
        fun ids(query: String) = repo.scoreQaEntries(
            entries, repo.tokenize(query), repo.rawQueryTokens(query)
        ).map { it.first.id }

        // The reported miss: "islam kya hai" was "Not
        // available yet". The islam entry now answers
        // first and no Durood entry floods in behind it.
        val islamIds = ids("islam kya hai")
        assertEquals("islam", islamIds.firstOrNull())
        assertFalse("d1" in islamIds)
        assertFalse("d2" in islamIds)
        assertEquals("aslam", ids("aslam").firstOrNull())
        assertEquals("salim", ids("salim").firstOrNull())
        // dard / fazal answer their own entry only — the
        // Durood entries carry the same skeleton through
        // generic raw words and stay out.
        assertEquals(listOf("dard"), ids("dard"))
        assertEquals(listOf("fazal"), ids("fazal"))
        // The generic raw forms themselves still count for
        // nobody, in either script, vocalised or not.
        assertTrue(ids("salam").isEmpty())
        assertTrue(ids("salaam").isEmpty())
        assertTrue(ids("سَلَام").isEmpty())
        assertTrue(ids("durood").isEmpty())
        assertTrue(ids("fazail").isEmpty())
        // A distinctive fazilat keyword still works.
        assertEquals(listOf("d1", "d2"), ids("khwab"))
    }

    // P3-2: the retry post-write judgement — a failed
    // re-read keeps the item pending (never marked
    // published on a guess), a gone/tombstoned doc is
    // DELETED, a live doc is PUBLISHED.
    @Test
    fun retryPostWriteOutcomeJudgement() {
        val repo = DuroodRepository(
            localDb = db,
            firestore = FirebaseFirestore.getInstance(),
            auth = FirebaseAuth.getInstance()
        )
        assertEquals(
            DuroodRepository.RetryPostWriteOutcome.STILL_PENDING,
            repo.retryPostWriteOutcome(
                readSucceeded = false, exists = false, data = null
            )
        )
        assertEquals(
            DuroodRepository.RetryPostWriteOutcome.STILL_PENDING,
            repo.retryPostWriteOutcome(
                readSucceeded = false, exists = true,
                data = mapOf("title" to "T")
            )
        )
        assertEquals(
            DuroodRepository.RetryPostWriteOutcome.DELETED,
            repo.retryPostWriteOutcome(
                readSucceeded = true, exists = false, data = null
            )
        )
        listOf<Any?>(true, 1, "yes").forEach { flag ->
            assertEquals(
                DuroodRepository.RetryPostWriteOutcome.DELETED,
                repo.retryPostWriteOutcome(
                    readSucceeded = true, exists = true,
                    data = mapOf(
                        "title" to "T", "deleted" to flag,
                        "deletedAtMillis" to now
                    )
                )
            )
        }
        assertEquals(
            DuroodRepository.RetryPostWriteOutcome.PUBLISHED,
            repo.retryPostWriteOutcome(
                readSucceeded = true, exists = true,
                data = mapOf("title" to "T", "deleted" to false)
            )
        )
    }

    // P3-3: the FCM immediate path re-judges at the post.
    // An item eligible at entry-time nowMillis but expired
    // by the real post time (the banner-download straddle)
    // does not post and is not marked dispatched; the
    // same shape inside its window posts (control).
    @Test
    fun fcmImmediateGateBlocksExpiryStraddle() = runBlocking<Unit> {
        val realNow = System.currentTimeMillis()
        val expired = AnnouncementItem(
            id = "gate-expired", title = "T", body = "B",
            startAtMillis = realNow - 120_000L,
            endAtMillis = realNow - 30_000L,
            updatedAtMillis = realNow - 120_000L
        )
        val handledExpired =
            AnnouncementNotificationHelper.handleIncomingFcmAnnouncement(
                context = context,
                item = expired,
                // Entry judged a minute ago, inside the
                // window; the post itself is after expiry.
                nowMillis = realNow - 60_000L,
                userIdOverride = "u_a",
                audienceContextOverride = AnnouncementAudienceContext()
            )
        assertFalse(handledExpired)
        assertTrue(trayNotifications().isEmpty())
        assertFalse(
            AnnouncementScheduleStore.wasPushDispatched(
                context, "gate-expired", expired.updatedAtMillis
            )
        )

        // Control: inside its window at post time, the
        // same handler posts and marks dispatched.
        AnnouncementFrequencyStore.resetForTest(context)
        AnnouncementScheduleStore.resetForTest(context)
        AnnouncementHistoryStore.resetForTest(context)
        val live = AnnouncementItem(
            id = "gate-live", title = "T", body = "B",
            startAtMillis = realNow - day,
            endAtMillis = realNow + day,
            updatedAtMillis = realNow - day
        )
        val handledLive =
            AnnouncementNotificationHelper.handleIncomingFcmAnnouncement(
                context = context,
                item = live,
                nowMillis = System.currentTimeMillis(),
                userIdOverride = "u_a",
                audienceContextOverride = AnnouncementAudienceContext()
            )
        assertTrue(handledLive)
        assertEquals(1, trayNotifications().size)
        assertTrue(
            AnnouncementScheduleStore.wasPushDispatched(
                context, "gate-live", live.updatedAtMillis
            )
        )
    }

    // P3-4: a glued Urdu year expands at import/write, so
    // the whole-word LIKE fetch meets "2023" and "پیپر";
    // Latin-glued and longer numbers never split. The
    // scorers judge the parts too.
    @Test
    fun gluedYearExpandsInFetchTextAndScorers() {
        val text = keywordsToText(listOf("پیپر2023"))
        assertTrue(" پیپر2023 " in text)
        assertTrue(" پیپر " in text)
        assertTrue(" 2023 " in text)
        val reversed = keywordsToText(listOf("2023پیپر"))
        assertTrue(" پیپر " in reversed)
        assertTrue(" 2023 " in reversed)
        // Codes, not years: never split.
        assertEquals(" paper2023 ", keywordsToText(listOf("paper2023")))
        assertEquals(" 12023 ", keywordsToText(listOf("12023")))

        // Import (parse) and entity write both carry the
        // parts in keywordsText.
        val parsed = LocalDataSync.parseBookArray(
            JSONArray(
                """[{"docId":"b1","title":"قطبی پیپر2023",
                    "type":"past_paper",
                    "driveUrl":"https://example.com/p",
                    "keywords":["پیپر2023"]}]"""
            )
        )
        assertTrue(" 2023 " in parsed[0].keywordsText)
        assertTrue(" پیپر " in parsed[0].keywordsText)
        val entity = LocalBookEntity.fromBookEntry(
            BookEntry(
                id = "b2", title = "قطبی پیپر2023",
                driveUrl = "https://example.com/p",
                keywords = listOf("پیپر2023")
            )
        )
        assertTrue(" 2023 " in entity.keywordsText)

        // keywordsNorm derivation carries the parts, not
        // the glued whole.
        val merged = mergeKeywordsNorm(
            emptyList(), listOf("پیپر2023"), emptyList()
        )
        assertTrue("پیپر" in merged)
        assertTrue("2023" in merged)
        assertFalse("پیپر2023" in merged)
        assertTrue(
            "2023" in deriveKeywordsNorm(listOf("پیپر2023"))
        )

        // Book scorer: a bare year now scores the glued
        // keyword; word + year score as two keywords.
        val books = BookRepository(context, db)
        val entry = BookEntry(
            id = "b1", title = "قطبی پیپر2023", type = "past_paper",
            driveUrl = "https://example.com/p",
            keywords = listOf("پیپر2023")
        )
        val byYear = books.scoreEntries(
            listOf(entry), listOf("2023"), requested = null
        )
        assertEquals(1, byYear.size)
        assertEquals(1, byYear[0].second)
        val byBoth = books.scoreEntries(
            listOf(entry), listOf("پیپر", "2023"), requested = null
        )
        assertEquals(2, byBoth[0].second)

        // Ask side: the query splits and the stored glued
        // keywordsNorm meets it in parts.
        val qa = QaRepository(context, db)
        assertEquals(
            listOf("پیپر", "2023"), qa.tokenize("پیپر2023")
        )
        val scored = qa.scoreQaEntries(
            listOf(
                QaEntry(
                    id = "q1", question = "پیپر2023", answer = "A",
                    title = "پیپر2023",
                    keywordsNorm = listOf("پیپر2023")
                )
            ),
            qa.tokenize("پیپر2023"),
            qa.rawQueryTokens("پیپر2023")
        )
        assertEquals(1, scored.size)
    }

    // P3-5: airaab folds on both sides of the one trigger
    // matcher — book/question routing, darja, audience
    // and set requests all hear a vocalised query, and a
    // vocalised stored side meets a bare trigger.
    @Test
    fun airaabFoldsInTriggerMatching() {
        assertTrue(containsWordTrigger("شَرْح", "شرح"))
        assertTrue(containsWordTrigger("شرح", "شَرْح"))
        assertTrue(isBookRequest("کِتَاب چاہیے"))
        assertTrue(isBookRequest("پِیپر"))
        assertTrue(isQuestionText("کَیَا یہ جائز ہے"))

        val books = BookRepository(context, db)
        assertEquals("عامہ اول", books.parseDarja("دَرْجَہ اولیٰ"))
        assertEquals("خاصہ اول", books.parseDarja("خَاصَہ اَوَّل"))
        assertEquals("boys", books.parseAudience("لَڑکوں کے پیپر"))
        assertEquals("girls", books.parseAudience("طَالِبَات کے پیپر"))
        assertTrue(books.isSetRequest("تَمَام جِلدیں"))
        // Stored side vocalised, trigger bare.
        assertTrue(
            books.entryDarjaMatches(
                BookEntry(
                    id = "b1", title = "خَاصَہ اَوَّل کی کتاب",
                    driveUrl = "https://example.com/b"
                ),
                "خاصہ اول"
            )
        )
        // Word boundaries survive the fold.
        assertFalse(containsWordTrigger("notebook", "note"))
        assertFalse(isBookRequest("notebook"))
    }
}
