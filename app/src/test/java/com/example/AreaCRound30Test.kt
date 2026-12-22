package com.example

import android.app.NotificationManager
import android.content.Context
import androidx.compose.ui.text.LinkAnnotation
import androidx.core.app.NotificationCompat
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAudience
import com.example.announcements.AnnouncementHistoryEntry
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementNotificationHelper
import com.example.data.local.AppDatabase
import com.example.data.local.normalizeKeywords
import com.example.data.local.stripArabicDiacritics
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.qa.QaEntry
import com.example.qa.QaRepository
import com.example.ui.components.buildLinkifiedAnnouncementBody
import com.example.ui.screens.scheduledAudienceLabel
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

// Round 30 Area C regression tests (written, not run
// here; the fold and the linkify pattern were verified
// case-by-case against a simulation / java.util.regex
// first).
@RunWith(RobolectricTestRunner::class)
class AreaCRound30Test {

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

    // F1: izafat/hamza forms fold to the plain letters —
    // مقدمہ/خلفائے/سورہ/مائة queries meet the stored
    // مقدمۂ/خلفاۓ/سورۀ/ماٸة forms.
    @Test
    fun izafatHamzaFormsFold() {
        assertEquals(
            stripArabicDiacritics("مقدمہ"),
            stripArabicDiacritics("مقدمۂ")
        )
        assertEquals(
            stripArabicDiacritics("خلفائے"),
            stripArabicDiacritics("خلفاۓ")
        )
        assertEquals(
            stripArabicDiacritics("سورہ"),
            stripArabicDiacritics("سورۀ")
        )
        assertEquals(
            stripArabicDiacritics("مائة"),
            stripArabicDiacritics("ماٸة")
        )
        assertEquals(
            normalizeKeywords(listOf("مقدمہ")),
            normalizeKeywords(listOf("مقدمۂ"))
        )
        assertEquals(
            normalizeKeywords(listOf("خلفائے")),
            normalizeKeywords(listOf("خلفاۓ"))
        )
    }

    // F2: honorific/bidi marks no longer shatter tokens —
    // قراءت finds the قراؑت title form, طلباء finds
    // طلبا<RLM>ء; U+0613/U+0614/U+0615 family too.
    @Test
    fun honorificAndBidiMarksFold() {
        assertEquals(
            stripArabicDiacritics("قراءت"),
            stripArabicDiacritics("قراؑت")
        )
        assertEquals(
            stripArabicDiacritics("قرات"),
            stripArabicDiacritics("قراؑت")
        )
        assertEquals(
            stripArabicDiacritics("طلباء"),
            stripArabicDiacritics("طلبا\u200Fء")
        )
        assertEquals(
            stripArabicDiacritics("طلباء"),
            stripArabicDiacritics("طلبا\u200Eء")
        )
        assertEquals(
            stripArabicDiacritics("راشدین"),
            stripArabicDiacritics("راشدینؓ")
        )
        assertEquals(
            stripArabicDiacritics("عطار"),
            stripArabicDiacritics("عطارؔ")
        )
        assertEquals(
            normalizeKeywords(listOf("قراءت")),
            normalizeKeywords(listOf("قراؑت"))
        )
        // Distinct words stay distinct (Round 28 guard).
        assertFalse(
            stripArabicDiacritics("سائل") ==
                stripArabicDiacritics("سال")
        )
    }

    // F3: drood/paak/fazaail + صلوات are generic like
    // durood/pak/fazail — one word alone floods nothing,
    // drood + distinctive word scores like durood +
    // distinctive word, صلوات + distinctive still finds.
    @Test
    fun droodPaakFazaailSalawatGeneric() {
        val repo = QaRepository(context, db)
        fun durood(
            id: String,
            keywords: List<String>,
            norm: List<String>
        ) = QaEntry(
            id = id, question = "Durood $id", answer = "A",
            title = "Durood $id",
            category = LocalDataSync.DUROOD_CATEGORY,
            keywords = keywords,
            keywordsNorm = norm
        )
        val entries = listOf(
            durood(
                "d1",
                listOf("drood", "durood", "paak", "fazaail", "khwab"),
                listOf("drd", "pk", "fzl", "khwb")
            ),
            durood(
                "d2",
                listOf("صلوات", "shifa"),
                listOf("صلوات", "shf")
            )
        )
        fun search(query: String) = repo.scoreQaEntries(
            entries,
            repo.tokenize(query),
            repo.rawQueryTokens(query)
        )
        assertTrue(search("drood").isEmpty())
        assertTrue(search("durood").isEmpty())
        assertTrue(search("paak").isEmpty())
        assertTrue(search("fazaail").isEmpty())
        assertTrue(search("صلوات").isEmpty())
        // Matched-count parity: drood khwab counts the
        // distinctive word only, exactly like durood.
        assertEquals(
            search("durood khwab").map { it.first.id to it.second },
            search("drood khwab").map { it.first.id to it.second }
        )
        assertEquals(
            listOf("d1"), search("drood khwab").map { it.first.id }
        )
        assertEquals(
            listOf("d2"), search("صلوات shifa").map { it.first.id }
        )
    }

    // F4: book parsers fold fullwidth digits like the
    // shared fold — darja, calendar year (query + stored
    // matcher), dedup key and volume number.
    @Test
    fun bookParsersFullwidthDigits() {
        val books = BookRepository(context, db)
        assertEquals("خاصہ اول", books.parseDarja("darja ３"))
        assertEquals(
            books.parseDarja("darja 3"),
            books.parseDarja("darja ３")
        )
        assertEquals(2023, books.parseCalendarYear("２０２３ paper"))
        assertTrue(books.containsCalendarYear("Paper ２０２３", 2023))
        assertFalse(books.containsCalendarYear("Paper １２０２３", 2023))
        assertEquals(
            books.bookDedupKey(BookEntry(title = "Bahar Jild 2")),
            books.bookDedupKey(BookEntry(title = "Bahar Jild ２"))
        )
        assertEquals(
            2,
            books.volumeNumber(BookEntry(title = "Bahar Jild ２"))
        )
        assertEquals(
            2,
            books.volumeNumber(
                BookEntry(title = "Bahar", volume = "Jild ２")
            )
        )
    }

    // F5: the remaining fullwidth punctuation stops the
    // linkify match; regressions unchanged.
    @Test
    fun announcementLinkifyFullwidthPunctuation() {
        val url = "https://example.com"
        for (mark in listOf(
            "\uFF0E", "\uFF20", "\uFF03",
            "\uFF1D", "\uFF5E", "\uFF40"
        )) {
            assertEquals(
                listOf("$url/x"),
                linkUrls("link $url/x${mark}agla")
            )
        }
        assertEquals(
            listOf("https://example.com:8080/x"),
            linkUrls("see https://example.com:8080/x end")
        )
        assertEquals(
            listOf("$url/x"), linkUrls("link $url/x\u060Cagla")
        )
        // Round 40 Area C (NEW9): percent-encoded
        // opened form, whole path.
        assertEquals(
            listOf("https://example.com/%D8%A7%D8%B1%D8%AF%D9%88"),
            linkUrls("go $url/اردو end")
        )
    }

    // F6: a stale cloud copy never reverts a newer local
    // history entry; a newer cloud copy still wins, a
    // tie keeps cloud-wins, expiry judged on the winner.
    @Test
    fun historyMergeVersionCompare() {
        val now = System.currentTimeMillis()
        val day = 86_400_000L
        val localV2 = AnnouncementItem(
            id = "r30_ann",
            title = "New title",
            body = "New body",
            startAtMillis = now - day,
            endAtMillis = now + day,
            updatedAtMillis = now
        )
        val local = listOf(
            AnnouncementHistoryEntry(
                announcement = localV2,
                recordedAtMillis = now,
                status = AnnouncementHistoryStore.STATUS_SHOWN
            )
        )
        val staleCloud = localV2.copy(
            title = "Old title",
            body = "Old body",
            updatedAtMillis = now - day
        )
        val mergedStale = AnnouncementHistoryStore
            .mergeWithCloudAnnouncements(
                local, listOf(staleCloud), nowMillis = now
            )
        assertEquals("New title", mergedStale.single().announcement.title)
        assertEquals("New body", mergedStale.single().announcement.body)

        val newerCloud = localV2.copy(
            title = "Cloud title",
            body = "Cloud body",
            updatedAtMillis = now + day
        )
        val mergedNewer = AnnouncementHistoryStore
            .mergeWithCloudAnnouncements(
                local, listOf(newerCloud), nowMillis = now
            )
        assertEquals(
            "Cloud title", mergedNewer.single().announcement.title
        )

        val tieCloud = localV2.copy(title = "Tie title")
        val mergedTie = AnnouncementHistoryStore
            .mergeWithCloudAnnouncements(
                local, listOf(tieCloud), nowMillis = now
            )
        assertEquals("Tie title", mergedTie.single().announcement.title)

        // Newer local extension survives a stale expired
        // cloud copy.
        val staleExpired = staleCloud.copy(endAtMillis = now - 1_000L)
        val mergedExtended = AnnouncementHistoryStore
            .mergeWithCloudAnnouncements(
                local, listOf(staleExpired), nowMillis = now
            )
        assertEquals(1, mergedExtended.size)
        assertEquals(
            "New title", mergedExtended.single().announcement.title
        )
    }

    // F7: starter ids trim on import (qa, book, durood);
    // padded/plain duplicates now collide; a
    // blank-after-trim id drops the row.
    @Test
    fun starterImportTrimsIds() {
        val qa = LocalDataSync.parseQaArray(
            JSONArray(
                """[
                  {"id":" qa_1 ","question":"Q","answer":"A"},
                  {"id":"qa_1","question":"Q2","answer":"A2"},
                  {"id":"   ","question":"Q3","answer":"A3"}
                ]"""
            )
        )
        assertEquals(listOf("qa_1", "qa_1"), qa.map { it.id })
        assertEquals(1, qa.distinctBy { it.id }.size)

        val books = LocalDataSync.parseBookArray(
            JSONArray(
                """[
                  {"docId":" b1 ","title":"Hidayah","type":"book"},
                  {"docId":"  ","id":" b2 ","title":"Notes","type":"notes"},
                  {"docId":" ","id":" ","title":"Dead","type":"book"}
                ]"""
            )
        )
        assertEquals(listOf("b1", "b2"), books.map { it.id })

        val durood = LocalDataSync.parseDuroodArray(
            JSONArray(
                """[
                  {"id":" d1 ","nameUr":"درود","fazilatUr":"F"},
                  {"id":"  ","nameUr":"درود","fazilatUr":"F"}
                ]"""
            )
        )
        assertEquals(listOf("d1"), durood.map { it.id })
    }

    // F8: below API 26 the cancel-all sweep derives
    // legacy hash ids from persisted copies (history
    // here) — a legacy copy whose id left the schedule
    // store is retracted, reminders survive.
    @Config(sdk = [25])
    @Test
    fun cancelAllTrayPre26LegacyIds() {
        val userId = "r30_tray_user"
        val now = System.currentTimeMillis()
        AnnouncementHistoryStore.recordAnnouncement(
            context, userId,
            AnnouncementItem(
                id = "r30_legacy",
                title = "T",
                body = "B",
                startAtMillis = now - 1_000L,
                endAtMillis = now + 86_400_000L,
                updatedAtMillis = now
            ),
            AnnouncementHistoryStore.STATUS_SHOWN,
            recordedAtMillis = now
        )
        assertTrue(
            "r30_legacy" in AnnouncementHistoryStore
                .allKnownAnnouncementIds(context)
        )
        val nm = context.getSystemService(
            Context.NOTIFICATION_SERVICE
        ) as NotificationManager
        fun notification(text: String) =
            NotificationCompat.Builder(context, "test")
                .setContentTitle("1 Crore")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .build()
        nm.notify(
            4000 + "r30_legacy".hashCode(),
            notification("Legacy announcement")
        )
        nm.notify(
            "announcement:r30_tagged", 4000,
            notification("Tagged announcement")
        )
        nm.notify(2001, notification("Reminder"))
        nm.notify(7001, notification("Update ready"))
        val shadowNm = Shadows.shadowOf(nm)
        assertEquals(4, shadowNm.allNotifications.size)

        AnnouncementNotificationHelper
            .cancelAllTrayNotifications(context)

        val remainingTexts = shadowNm.allNotifications.mapNotNull {
            it.extras
                ?.getCharSequence(android.app.Notification.EXTRA_TEXT)
                ?.toString()
        }.toSet()
        assertEquals(setOf("Reminder", "Update ready"), remainingTexts)
    }

    // F9: a non-numeric volume label no longer blocks
    // the title parse; an invalid numeric volume still
    // refuses. Round 33 Area C (P4-1): "Hissa Awwal"
    // is no longer a numberless label — the ordinal
    // word IS volume 1 and the volume field wins over
    // the title, exactly as "Hissa 1" would.
    @Test
    fun volumeLabelFallsBackToTitle() {
        val books = BookRepository(context, db)
        assertEquals(
            1,
            books.volumeNumber(
                BookEntry(
                    title = "Bahar-e-Shariat Jild 2",
                    volume = "Hissa Awwal"
                )
            )
        )
        assertEquals(
            1,
            books.volumeNumber(
                BookEntry(
                    title = "Bahar-e-Shariat",
                    volume = "Hissa Awwal"
                )
            )
        )
        assertNull(
            books.volumeNumber(
                BookEntry(
                    title = "Bahar-e-Shariat Jild 2",
                    volume = "-5"
                )
            )
        )
        assertEquals(
            3,
            books.volumeNumber(
                BookEntry(
                    title = "Bahar-e-Shariat Jild 2",
                    volume = "Jild 3"
                )
            )
        )
    }

    // F10: audience labels — daily-target wording and
    // the singular day.
    @Test
    fun scheduledAudienceLabels() {
        assertEquals(
            "Everyone",
            scheduledAudienceLabel(AnnouncementAudience.ALL, 3)
        )
        assertEquals(
            "Daily target incomplete",
            scheduledAudienceLabel(
                AnnouncementAudience.INCOMPLETE_DAILY_TARGET, 3
            )
        )
        assertEquals(
            "Inactive 1 day",
            scheduledAudienceLabel(
                AnnouncementAudience.INACTIVE_DAYS, 1
            )
        )
        assertEquals(
            "Inactive 3 days",
            scheduledAudienceLabel(
                AnnouncementAudience.INACTIVE_DAYS, 3
            )
        )
        assertEquals(
            "Unknown audience (not shown)",
            scheduledAudienceLabel(AnnouncementAudience.UNKNOWN, 3)
        )
    }
}
