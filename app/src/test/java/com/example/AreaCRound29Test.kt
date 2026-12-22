package com.example

import android.app.NotificationManager
import android.content.Context
import androidx.compose.ui.text.LinkAnnotation
import androidx.core.app.NotificationCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAudience
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementNotificationHelper
import com.example.announcements.AnnouncementParser
import com.example.data.local.AppDatabase
import com.example.data.local.LocalQaEntity
import com.example.data.local.normalizeKeywords
import com.example.data.local.normalizeUrduDigits
import com.example.data.local.stripArabicDiacritics
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.qa.QaEntry
import com.example.qa.QaRepository
import com.example.ui.components.announcementDayCountInput
import com.example.ui.components.announcementDurationDaysFieldError
import com.example.ui.components.announcementInactiveDaysFieldError
import com.example.ui.components.buildLinkifiedAnnouncementBody
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

// Round 29 Area C regression tests (written, not run here;
// the linkify pattern and the search fold were verified
// case-by-case against a regex/fold simulation first).
@RunWith(RobolectricTestRunner::class)
class AreaCRound29Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(context)
        }
        FirebaseAuth.getInstance().signOut()
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun linkUrls(body: String): List<String> {
        val linkified = buildLinkifiedAnnouncementBody(body)
        return linkified.getLinkAnnotations(0, linkified.length)
            .map { (it.item as LinkAnnotation.Url).url }
    }

    // F1: durud (and darud/dorud) are generic like durood —
    // one word alone floods nothing, durud + a distinctive
    // fazilat word still finds its entry.
    @Test
    fun durudGenericLikeDurood() {
        val repo = QaRepository(context, db)
        fun durood(
            id: String,
            name: String,
            keywords: List<String>,
            norm: List<String>
        ) = QaEntry(
            id = id, question = name, answer = "A",
            title = name,
            category = LocalDataSync.DUROOD_CATEGORY,
            keywords = keywords,
            keywordsNorm = norm
        )
        val entries = listOf(
            durood(
                "d1", "Durood-e-Taj",
                listOf("durud", "khwab"),
                listOf("drd", "khwb")
            ),
            durood(
                "d2", "Durood-e-Shifa",
                listOf("durud", "shifa"),
                listOf("drd", "shf")
            )
        )
        fun search(query: String) = repo.scoreQaEntries(
            entries,
            repo.tokenize(query),
            repo.rawQueryTokens(query)
        ).map { it.first.id }
        assertTrue(search("durud").isEmpty())
        assertTrue(search("darud").isEmpty())
        assertTrue(search("dorud").isEmpty())
        assertTrue(search("durood").isEmpty())
        assertEquals(listOf("d1"), search("durud khwab"))
        assertEquals(listOf("d2"), search("durud shifa"))
        assertEquals(listOf("d1"), search("khwab"))
    }

    // F2: fractional volume queries are judged whole —
    // never truncated to the integer part (or, bare
    // trailing, to the digit after the dot); 2.0 is
    // volume 2 like the stored side; the dedup key strips
    // "Jild 2.5" whole.
    @Test
    fun fractionalVolumeQueries() {
        val books = BookRepository(context, db)
        assertNull(books.requestedVolume("Bahar-e-Shariat Jild 2.5"))
        assertNull(books.requestedVolume("Bahar-e-Shariat 2.5 jild"))
        assertNull(books.requestedVolume("Bahar-e-Shariat 2.5"))
        assertEquals(2, books.requestedVolume("Bahar-e-Shariat Jild 2.0"))
        assertEquals(2, books.requestedVolume("Bahar-e-Shariat Jild 2"))
        assertEquals(2, books.requestedVolume("Bahar-e-Shariat 2"))

        assertNull(books.firstVolumesCount("pehli 2.5 jild"))
        assertNull(books.firstVolumesCount("first 2.5 volumes"))
        assertEquals(2, books.firstVolumesCount("pehli 2.0 jild"))
        assertEquals(3, books.firstVolumesCount("pehli 3 jild"))

        val fractional = books.bookDedupKey(
            BookEntry(title = "Bahar-e-Shariat Jild 2.5")
        )
        val plain = books.bookDedupKey(
            BookEntry(title = "Bahar-e-Shariat")
        )
        assertEquals(plain, fractional)
    }

    // F3: Urdu/Arabic-Indic/fullwidth digits fold on input
    // and in the validators — ۹۹۹ meets the honest max
    // error, ٧/７ are a valid 7.
    @Test
    fun scheduleDayCountDigitFolding() {
        assertEquals("999", announcementDayCountInput("۹۹۹"))
        assertEquals("7", announcementDayCountInput("٧"))
        assertEquals("7", announcementDayCountInput("７"))
        assertEquals("365", announcementDayCountInput("٣٦٥"))
        assertEquals("999", normalizeUrduDigits("９９９"))

        assertEquals(
            "Inactive days must be 365 or less.",
            announcementInactiveDaysFieldError("۹۹۹")
        )
        assertNull(announcementInactiveDaysFieldError("٧"))
        assertNull(announcementInactiveDaysFieldError("７"))
        assertEquals(
            "Duration must be 365 days or less.",
            announcementDurationDaysFieldError("۹۹۹")
        )
        assertNull(announcementDurationDaysFieldError("٧"))
        assertNull(announcementDurationDaysFieldError(""))
    }

    // F4: fullwidth opening brackets and the remaining
    // format characters stop the linkify match; R26-R28
    // behaviour is unchanged.
    @Test
    fun announcementLinkifyFullwidthOpenersAndFormatChars() {
        val url = "https://example.com"
        assertEquals(
            listOf(url), linkUrls("$url\uFF08note\uFF09")
        )
        assertEquals(
            listOf(url), linkUrls("$url\uFF3Bx\uFF3D")
        )
        assertEquals(
            listOf(url), linkUrls("$url\uFF5Bx\uFF5D")
        )
        for (mark in listOf(
            "\u2061", "\u2062", "\u2063", "\u2064",
            "\u206A", "\u206B", "\u206F"
        )) {
            assertEquals(
                listOf("$url/x"),
                linkUrls("link $url/x${mark}agla")
            )
        }
        // Regressions: closers, Urdu punctuation, NBSP,
        // port/path punctuation, non-ASCII path.
        assertEquals(
            listOf(url), linkUrls("$url\uFF09agla")
        )
        assertEquals(
            listOf("$url/x"), linkUrls("link $url/x\u060Cagla")
        )
        assertEquals(
            listOf("$url/x"), linkUrls("link $url/x\u00A0agla")
        )
        assertEquals(
            listOf("https://example.com:8080/x"),
            linkUrls("see https://example.com:8080/x end")
        )
        // Round 40 Area C (NEW9): the opened form is
        // percent-encoded; the path is never truncated.
        assertEquals(
            listOf("https://example.com/%D8%A7%D8%B1%D8%AF%D9%88"),
            linkUrls("go https://example.com/اردو end")
        )
    }

    // F5: ZWJ joins like ZWNJ; ﷲ meets الله; ﷺ folds to
    // the generic salat token (no flood alone, a
    // distinctive second word still finds); the letter
    // ligatures and ornate parentheses in the data fold.
    @Test
    fun searchFoldZwjAndPresentationForms() {
        assertEquals(
            stripArabicDiacritics("میخواهم"),
            stripArabicDiacritics("می\u200Dخواهم")
        )
        assertEquals(
            stripArabicDiacritics("الله"),
            stripArabicDiacritics("\uFDF2")
        )
        assertEquals(
            stripArabicDiacritics("صلوۃ"),
            stripArabicDiacritics("\uFDFA")
        )
        assertEquals(
            normalizeKeywords(listOf("اللہ")),
            normalizeKeywords(listOf("\uFC33اللہ\uFCD3"))
        )
        assertEquals(
            normalizeKeywords(listOf("اللہ")),
            normalizeKeywords(listOf("\uFD3Fاللہ\uFD3E"))
        )

        val entries = listOf(
            QaEntry(
                id = "zwj1",
                question = "Pehla sawal",
                answer = "Jawab",
                keywords = listOf("می\u200Dخواهم", "نماز")
            ),
            QaEntry(
                id = "allah1",
                question = "Doosra sawal",
                answer = "Jawab",
                keywords = listOf("الله", "نماز")
            )
        )
        runBlocking {
            db.localQaDao().insertAll(
                entries.map { LocalQaEntity.fromQaEntry(it) }
            )
        }
        val repo = QaRepository(context, db)
        assertEquals(
            listOf("zwj1"),
            runBlocking {
                repo.searchKeyword("میخواهم نماز")
            }.entries.map { it.id }
        )
        assertEquals(
            listOf("allah1"),
            runBlocking {
                repo.searchKeyword("\uFDF2 نماز")
            }.entries.map { it.id }
        )

        // ﷺ alone behaves like salat/durood alone; with a
        // distinctive word it finds the entry carrying ﷺ.
        val durood = QaEntry(
            id = "d1",
            question = "Durood-e-Taj",
            answer = "A",
            title = "Durood-e-Taj",
            category = LocalDataSync.DUROOD_CATEGORY,
            keywords = listOf("\uFDFA", "khwab"),
            keywordsNorm = listOf(
                stripArabicDiacritics("\uFDFA"), "khwb"
            )
        )
        fun search(query: String) = repo.scoreQaEntries(
            listOf(durood),
            repo.tokenize(query),
            repo.rawQueryTokens(query)
        ).map { it.first.id }
        assertTrue(search("\uFDFA").isEmpty())
        assertEquals(listOf("d1"), search("\uFDFA khwab"))
    }

    // F6: a title-only newer version shows its new title
    // (and window/audience) with the previous body; a
    // blank title+body status re-record and an older
    // title-only copy keep the stored copy whole.
    @Test
    fun historyTitleOnlyUpdateWins() {
        val userId = "r29_history_user"
        val now = System.currentTimeMillis()
        val original = AnnouncementItem(
            id = "r29_ann",
            title = "Old title",
            body = "Old body",
            startAtMillis = now - 1_000L,
            endAtMillis = now + 86_400_000L,
            updatedAtMillis = now
        )
        AnnouncementHistoryStore.recordAnnouncement(
            context, userId, original,
            AnnouncementHistoryStore.STATUS_SHOWN,
            recordedAtMillis = now
        )
        val titleOnly = original.copy(
            title = "New title",
            body = "",
            endAtMillis = now + 2 * 86_400_000L,
            targetAudience = AnnouncementAudience.INACTIVE_DAYS,
            updatedAtMillis = now + 1_000L
        )
        AnnouncementHistoryStore.recordAnnouncement(
            context, userId, titleOnly,
            AnnouncementHistoryStore.STATUS_RECEIVED,
            recordedAtMillis = now + 1_000L
        )
        var stored = AnnouncementHistoryStore
            .getHistoryNewestFirst(context, userId)
            .first { it.announcement.id == "r29_ann" }
            .announcement
        assertEquals("New title", stored.title)
        assertEquals("Old body", stored.body)
        assertEquals(now + 2 * 86_400_000L, stored.endAtMillis)
        assertEquals(
            AnnouncementAudience.INACTIVE_DAYS,
            stored.targetAudience
        )
        assertEquals(now + 1_000L, stored.updatedAtMillis)

        // Pure status re-record (blank title+body): the
        // stored copy stays whole, only status advances.
        AnnouncementHistoryStore.recordAnnouncement(
            context, userId,
            stored.copy(title = "", body = ""),
            AnnouncementHistoryStore.STATUS_DISMISSED,
            recordedAtMillis = now + 2_000L
        )
        stored = AnnouncementHistoryStore
            .getHistoryNewestFirst(context, userId)
            .first { it.announcement.id == "r29_ann" }
            .announcement
        assertEquals("New title", stored.title)
        assertEquals("Old body", stored.body)

        // An older title-only copy never regresses it.
        AnnouncementHistoryStore.recordAnnouncement(
            context, userId,
            original.copy(title = "Stale title", body = ""),
            AnnouncementHistoryStore.STATUS_RECEIVED,
            recordedAtMillis = now + 3_000L
        )
        stored = AnnouncementHistoryStore
            .getHistoryNewestFirst(context, userId)
            .first { it.announcement.id == "r29_ann" }
            .announcement
        assertEquals("New title", stored.title)
    }

    // F7: an explicit non-positive/malformed end is
    // expired, not open-ended; absent stays open; a valid
    // future end (or valid alias beside a malformed
    // primary) is eligible.
    @Test
    fun explicitNonPositiveEndFailsClosed() {
        val now = System.currentTimeMillis()
        val day = 86_400_000L
        fun parse(data: Map<String, Any?>) =
            AnnouncementParser.parseAnnouncementDocument(
                id = "a1",
                data = mapOf(
                    "title" to "T", "body" to "B",
                    "startAtMillis" to now - day
                ) + data,
                allowInactiveOrExpired = true
            )
        assertEquals(0L, parse(mapOf("endAtMillis" to 0L))?.endAtMillis)
        assertEquals(0L, parse(mapOf("endAt" to -5L))?.endAtMillis)
        assertEquals(0L, parse(mapOf("endAtMillis" to "0"))?.endAtMillis)
        assertEquals(
            0L, parse(mapOf("endAtMillis" to "garbage"))?.endAtMillis
        )
        assertEquals(
            Long.MAX_VALUE, parse(emptyMap())?.endAtMillis
        )
        assertEquals(
            Long.MAX_VALUE,
            parse(mapOf("endAtMillis" to null))?.endAtMillis
        )
        assertEquals(
            now + day,
            parse(mapOf("endAtMillis" to now + day))?.endAtMillis
        )
        // A valid alias beside a malformed primary wins.
        assertEquals(
            now + day,
            parse(
                mapOf(
                    "endAt" to 0L,
                    "endAtMillis" to now + day
                )
            )?.endAtMillis
        )
        // Without allowInactiveOrExpired the expired end
        // is not eligible at all.
        assertNull(
            AnnouncementParser.parseAnnouncementDocument(
                id = "a1",
                data = mapOf(
                    "title" to "T", "body" to "B",
                    "startAtMillis" to now - day,
                    "endAtMillis" to 0L
                )
            )
        )
    }

    // Tray: cancelAllTrayNotifications retracts tagged
    // and legacy announcement items (even ids no longer
    // in the schedule store) and leaves reminders alone.
    @Test
    fun cancelAllTrayNotificationsRetractsAnnouncementsOnly() {
        val nm = context.getSystemService(
            Context.NOTIFICATION_SERVICE
        ) as NotificationManager
        fun notification(text: String, channel: String) =
            NotificationCompat.Builder(context, channel)
                .setContentTitle("1 Crore")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .build()
        nm.notify(
            "announcement:r29_gone",
            4000,
            notification(
                "Announcement",
                AnnouncementNotificationHelper.CHANNEL_ID
            )
        )
        nm.notify(
            4000 + "r29_legacy".hashCode(),
            notification(
                "Legacy announcement",
                AnnouncementNotificationHelper.CHANNEL_ID
            )
        )
        nm.notify(
            2001,
            notification("Reminder", "test")
        )
        val shadowNm = Shadows.shadowOf(nm)
        assertEquals(3, shadowNm.allNotifications.size)

        AnnouncementNotificationHelper
            .cancelAllTrayNotifications(context)

        val remainingTexts = shadowNm.allNotifications.mapNotNull {
            it.extras
                ?.getCharSequence(android.app.Notification.EXTRA_TEXT)
                ?.toString()
        }
        assertEquals(listOf("Reminder"), remainingTexts)
    }
}
