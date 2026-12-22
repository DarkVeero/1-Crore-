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
import com.example.announcements.AnnouncementParser
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.legacyAnnouncementTrayNotificationId
import com.example.announcements.legacyTrayCancelId
import com.example.data.local.AppDatabase
import com.example.data.local.expandKeywordsNorm
import com.example.data.local.normalizeKeywords
import com.example.data.local.stripArabicDiacritics
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.qa.QaEntry
import com.example.qa.QaRepository
import com.example.qa.boundedConfigString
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

// Round 31 Area C regression tests (written, not run
// here; the linkify pattern was verified against
// java.util.regex and the fold/stopword census against
// starter-v12 first).
@RunWith(RobolectricTestRunner::class)
class AreaCRound31Test {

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

    // P1: the merged companion — the Round 10 log-id
    // helpers live in the class's ONE companion object.
    @Test
    fun qaRepositoryCompanionMerged() {
        assertEquals(
            "qa_123_abc",
            QaRepository.unansweredLogId(123L, "abc")
        )
        assertEquals(
            "book", QaRepository.normalizedUnansweredType("book")
        )
        assertEquals(
            "question",
            QaRepository.normalizedUnansweredType("other")
        )
    }

    // P3-1: every remaining fullwidth/CJK punctuation
    // stops the linkify match; a fullwidth-letter path
    // and the old regressions still linkify whole.
    @Test
    fun announcementLinkifyFullwidthCjkPunctuation() {
        val url = "https://example.com/x"
        val stops = listOf(
            "＜", "＞", "＂", "「", "」", "『", "』", "／", "＿",
            "－", "＋", "％", "＆", "＇", "｡", "､", "･", "·",
            "‥", "․", "〜", "｟", "｠", "〈", "〉", "《", "》",
            "〔", "〕", "〖", "〗", "〘", "〙", "〚", "〛",
            "﹟", "﹠", "‹", "›", "‚", "„", "†", "‡", "⁄",
            // Round 26-30 regressions.
            "،", "؟", "。", "，", "？", "！", "；", "：", "（",
            "）", "［", "］", "｛", "｝", "｜", "＼", "＾", "、",
            "．", "＠", "＃", "＝", "～", "｀", "…", "—", "•"
        )
        for (mark in stops) {
            assertEquals(
                "stop $mark",
                listOf(url),
                linkUrls("link $url${mark}agla word")
            )
        }
        // Fullwidth letters in a path stay (IRI
        // letters), opened percent-encoded
        // (Round 40 Area C NEW9), never truncated.
        assertEquals(
            listOf(
                "https://example.com/" +
                    "%EF%BD%84%EF%BD%95%EF%BD%92" +
                    "%EF%BD%8F%EF%BD%8F%EF%BD%84"
            ),
            linkUrls("go https://example.com/ｄｕｒｏｏｄ end")
        )
        assertEquals(
            listOf("https://example.com/a_b-c~d?x=1&y=2#frag"),
            linkUrls("see https://example.com/a_b-c~d?x=1&y=2#frag end")
        )
        assertEquals(
            listOf(url), linkUrls("(link $url).")
        )
    }

    // P3-2: filler stopwords drop on the query side AND
    // the stored derivation; a filler-only entry cannot
    // pass the floor, a real query still finds its entry.
    // "will" stays a book token (madani will).
    @Test
    fun fillerStopwordsNeverPassFloor() {
        val repo = QaRepository(context, db)
        val books = BookRepository(context, db)
        assertEquals(
            listOf("rlng", "fstng", "rmdn"),
            repo.tokenize("ruling on fasting in ramadan")
        )
        assertTrue(
            repo.tokenize("par wala karna hota batao").isEmpty()
        )
        assertTrue(
            repo.tokenize("پر ہو لیے والا بعد کرنا").isEmpty()
        )
        assertTrue(repo.tokenize("will").isEmpty())
        assertTrue("will" in books.tokenize("madani will"))
        // Stored side: filler never derives into the norm.
        assertEquals(
            listOf("fstng"),
            expandKeywordsNorm(listOf("in on fasting"))
        )
        val fillerOnly = QaEntry(
            id = "filler",
            question = "What is in it and on it",
            answer = "A",
            title = "In and on",
            keywords = listOf("in", "on"),
            keywordsNorm = listOf("in", "on")
        )
        val real = QaEntry(
            id = "real",
            question = "Ruling on fasting in Ramadan",
            answer = "A",
            title = "Fasting in Ramadan",
            keywords = listOf("fasting", "ramadan"),
            keywordsNorm = listOf("fstng", "rmdn")
        )
        fun search(query: String) = repo.scoreQaEntries(
            listOf(fillerOnly, real),
            repo.tokenize(query),
            repo.rawQueryTokens(query)
        ).map { it.first.id }
        assertEquals(
            listOf("real"),
            search("ruling on fasting in ramadan")
        )
    }

    // P3-3: merge borrow-body, duplicate cloud ids keep
    // newest, pending flags clear on the winner.
    @Test
    fun historyMergeBorrowBodyNewestDedupePendingClear() {
        val now = System.currentTimeMillis()
        val day = 86_400_000L
        val localItem = AnnouncementItem(
            id = "r31_ann",
            title = "Old title",
            body = "Stored body",
            startAtMillis = now - day,
            endAtMillis = now + day,
            updatedAtMillis = now - day,
            cloudPublished = false,
            needsRepush = true,
            pendingOwnerUserId = "owner1"
        )
        val local = listOf(
            AnnouncementHistoryEntry(
                announcement = localItem,
                recordedAtMillis = now,
                status = AnnouncementHistoryStore.STATUS_SHOWN
            )
        )
        // Title-only newer cloud copy borrows the body.
        val titleOnlyCloud = localItem.copy(
            title = "New title",
            body = "",
            updatedAtMillis = now,
            cloudPublished = true,
            needsRepush = false,
            pendingOwnerUserId = ""
        )
        val merged = AnnouncementHistoryStore
            .mergeWithCloudAnnouncements(
                local, listOf(titleOnlyCloud), nowMillis = now
            ).single().announcement
        assertEquals("New title", merged.title)
        assertEquals("Stored body", merged.body)
        assertFalse(merged.isPendingWork)

        // Newer LOCAL pending winner: body borrows from
        // cloud, pending flags clear in history.
        val localPendingNewer = listOf(
            AnnouncementHistoryEntry(
                announcement = localItem.copy(
                    title = "Local new",
                    body = "",
                    updatedAtMillis = now + day
                ),
                recordedAtMillis = now,
                status = AnnouncementHistoryStore.STATUS_SHOWN
            )
        )
        val cloudOlder = localItem.copy(
            title = "Cloud old",
            body = "Cloud body",
            updatedAtMillis = now,
            cloudPublished = true,
            needsRepush = false,
            pendingOwnerUserId = ""
        )
        val mergedLocal = AnnouncementHistoryStore
            .mergeWithCloudAnnouncements(
                localPendingNewer, listOf(cloudOlder),
                nowMillis = now
            ).single().announcement
        assertEquals("Local new", mergedLocal.title)
        assertEquals("Cloud body", mergedLocal.body)
        assertFalse(mergedLocal.isPendingWork)
        assertEquals("", mergedLocal.pendingOwnerUserId)

        // Duplicate cloud ids: newest copy wins wherever
        // it sits in the list.
        val stale = cloudOlder.copy(
            title = "Stale", updatedAtMillis = now - day
        )
        val fresh = cloudOlder.copy(
            title = "Fresh", updatedAtMillis = now
        )
        val deduped = AnnouncementHistoryStore
            .mergeWithCloudAnnouncements(
                emptyList(), listOf(stale, fresh),
                nowMillis = now
            )
        assertEquals(1, deduped.size)
        assertEquals("Fresh", deduped.single().announcement.title)
    }

    // P3-4: one corrupt prefs source never aborts the
    // pre-26 tray sweep — the good sources still cancel.
    @Config(sdk = [25])
    @Test
    fun corruptPrefsDoNotAbortTraySweep() {
        val now = System.currentTimeMillis()
        AnnouncementHistoryStore.recordAnnouncement(
            context, "r31_user",
            AnnouncementItem(
                id = "r31_legacy",
                title = "T",
                body = "B",
                startAtMillis = now - 1_000L,
                endAtMillis = now + 86_400_000L,
                updatedAtMillis = now
            ),
            AnnouncementHistoryStore.STATUS_SHOWN,
            recordedAtMillis = now
        )
        // Corrupt: schedule items as an Int, dispatched
        // guard as a String, another user's history as Int.
        context.getSharedPreferences(
            "one_crore_scheduled_announcements_prefs",
            Context.MODE_PRIVATE
        ).edit()
            .putInt("scheduled_announcement_items", 7)
            .putString("dispatched_push_announcement_ids", "broken")
            .commit()
        context.getSharedPreferences(
            "one_crore_announcement_history_prefs",
            Context.MODE_PRIVATE
        ).edit()
            .putInt("history_items_bad_user", 7)
            .commit()
        // The corrupt reads themselves never throw.
        assertTrue(
            AnnouncementScheduleStore
                .getAllAnnouncements(context).isEmpty()
        )
        assertTrue(
            AnnouncementScheduleStore
                .allDispatchedAnnouncementIds(context).isEmpty()
        )
        assertTrue(
            "r31_legacy" in AnnouncementHistoryStore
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
            legacyAnnouncementTrayNotificationId("r31_legacy"),
            notification("Legacy announcement")
        )
        nm.notify(
            "announcement:r31_tagged", 4000,
            notification("Tagged announcement")
        )
        nm.notify(2001, notification("Reminder"))
        nm.notify(7001, notification("Update ready"))

        AnnouncementNotificationHelper
            .cancelAllTrayNotifications(context)

        val remainingTexts = Shadows.shadowOf(nm)
            .allNotifications.mapNotNull {
                it.extras
                    ?.getCharSequence(
                        android.app.Notification.EXTRA_TEXT
                    )?.toString()
            }.toSet()
        assertEquals(
            setOf("Reminder", "Update ready"), remainingTexts
        )
    }

    // P4-9: a legacy hash landing on a reserved tray id
    // is never cancelled untagged.
    @Test
    fun legacyTrayCancelSkipsReservedIds() {
        // "ghh_aaq".hashCode() == 3001, so its legacy id
        // is exactly the update tray id 7001.
        assertEquals(
            7001, legacyAnnouncementTrayNotificationId("ghh_aaq")
        )
        assertNull(legacyTrayCancelId("ghh_aaq"))
        assertEquals(
            legacyAnnouncementTrayNotificationId("r31_legacy"),
            legacyTrayCancelId("r31_legacy")
        )
    }

    // P4-5/6/7: volume judging, first-volume, audience
    // both/forms, darja fallthrough + hyphen, requested
    // volume forms.
    @Test
    fun bookVolumeAudienceDarjaForms() {
        val books = BookRepository(context, db)
        // Invalid numeric volume refuses the title too,
        // whatever digit script it is written in.
        for (bad in listOf("2.5", "۹۹۹۹", "９９９９", "9999")) {
            assertNull(
                "volume $bad",
                books.volumeNumber(
                    BookEntry(
                        title = "Bahar-e-Shariat Jild 2",
                        volume = bad
                    )
                )
            )
        }
        // Round 33 Area C (P4-1): "Jild Awwal" carries
        // its number as an ordinal word — volume 1,
        // the field wins over the title.
        assertEquals(
            1,
            books.volumeNumber(
                BookEntry(
                    title = "Bahar-e-Shariat Jild 2",
                    volume = "Jild Awwal"
                )
            )
        )
        // First volume singular = first only.
        assertEquals(1, books.firstVolumesCount("pehli jild"))
        assertEquals(1, books.firstVolumesCount("first volume"))
        assertNull(books.firstVolumesCount("pehli jilden"))
        assertNull(books.firstVolumesCount("first volumes"))
        assertEquals(3, books.firstVolumesCount("pehli 3 jild"))
        // Audience: both named = no restriction; forms.
        assertNull(books.parseAudience("boys girls dono"))
        assertNull(books.parseAudience("لڑکے لڑکیاں"))
        assertEquals("boys", books.parseAudience("لڑکے"))
        assertEquals("boys", books.parseAudience("طلبا"))
        assertEquals("boys", books.parseAudience("boy"))
        assertEquals("girls", books.parseAudience("لڑکیاں"))
        assertEquals("girls", books.parseAudience("girl"))
        // Darja hyphen forms.
        assertEquals("خاصہ اول", books.parseDarja("darja-3"))
        assertEquals("خاصہ اول", books.parseDarja("year-3"))
        // Non-canonical stored darja falls through.
        assertTrue(
            books.entryDarjaMatches(
                BookEntry(
                    title = "Hidayah",
                    darja = "Sadisa",
                    yearUr = "عالیہ دوم"
                ),
                "عالیہ دوم"
            )
        )
        assertTrue(
            books.entryDarjaMatches(
                BookEntry(
                    title = "Hidayah",
                    darja = "سادسہ",
                    keywords = listOf("عالیہ", "دوم")
                ),
                "عالیہ دوم"
            )
        )
        // Canonical stored darja still decides.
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
        // Requested volume forms.
        assertEquals(2, books.requestedVolume("hissa 2"))
        assertEquals(2, books.requestedVolume("part 2"))
        assertEquals(2, books.requestedVolume("jild:2"))
        assertEquals(2, books.requestedVolume("2nd jild"))
        assertEquals(2, books.requestedVolume("dusri jild"))
        assertEquals(2, books.requestedVolume("دوسری جلد"))
        assertEquals(3, books.requestedVolume("third volume"))
        assertNull(books.requestedVolume("dusri kitab"))
    }

    // P4-8: import trims, durood active flag, strict
    // manifest URL.
    @Test
    fun localDataImportTrimsActiveManifestUrl() {
        val qa = LocalDataSync.parseQaArray(
            JSONArray(
                """[{"id":"q1","question":"Q","answer":"A",
                    "bookName":" Hidayah ",
                    "linkedDuroodId":" d1 "}]"""
            )
        )
        assertEquals("Hidayah", qa.single().bookName)
        assertEquals("d1", qa.single().linkedDuroodId)

        val durood = LocalDataSync.parseDuroodArray(
            JSONArray(
                """[{"id":"d1","nameUr":"درود","fazilatUr":"F",
                    "active":false},
                   {"id":"d2","nameUr":"درود","fazilatUr":"F"}]"""
            )
        )
        assertFalse(durood[0].active)
        assertTrue(durood[1].active)

        val books = LocalDataSync.parseBookArray(
            JSONArray(
                """[{"docId":"b1","title":"Hidayah",
                    "bookName":" Hidayah ","topic":" Fiqh ",
                    "year":" 2022 ","yearUr":" عالیہ دوم ",
                    "audience":" boys "}]"""
            )
        )
        val book = books.single()
        assertEquals("Hidayah", book.bookName)
        assertEquals("Fiqh", book.topic)
        assertNull(book.year)
        assertEquals("عالیہ دوم", book.yearUr)
        assertEquals("boys", book.audience)

        fun manifest(url: String) = LocalDataSync.parseManifest(
            """{"version":13,"files":{"starter":{
                "url":"$url",
                "sha256":"${"a".repeat(64)}","bytes":100,
                "entries":{"qa":1}}}}""",
            requireHttpsUrls = true
        )
        // Round 43 Area C: qa-only entries mean zero
        // notes/books counts — the starter rejects
        // (R42 F4); full counts parse as before.
        assertNull(
            manifest(
                "https://raw.githubusercontent.com/x/y.json.gz"
            )?.starter
        )
        val fullCounts = LocalDataSync.parseManifest(
            """{"version":13,"files":{"starter":{
                "url":"https://raw.githubusercontent.com/x/y.json.gz",
                "sha256":"${"a".repeat(64)}","bytes":100,
                "entries":{"qa":1,"notes":1,"books":1}}}}""",
            requireHttpsUrls = true
        )
        assertTrue(fullCounts?.starter != null)
        for (bad in listOf(
            "https://trusted@evil.example/x.json.gz",
            "https:///x.json.gz",
            "https://example.com/x y.json.gz",
            "http://example.com/x.json.gz"
        )) {
            assertNull("url $bad", manifest(bad)?.starter)
        }
    }

    // P4-10: fold gaps — hamza forms, ligatures,
    // fullwidth Latin, accents; ھ stays distinct.
    @Test
    fun foldGaps() {
        assertEquals(
            stripArabicDiacritics("موطا"),
            stripArabicDiacritics("مٶطا")
        )
        assertEquals(
            stripArabicDiacritics("مؤطا"),
            stripArabicDiacritics("مٶطا")
        )
        assertEquals(
            stripArabicDiacritics("اللہ"),
            stripArabicDiacritics("ٱللّٰه")
        )
        assertEquals(
            stripArabicDiacritics("بسم اللہ"),
            stripArabicDiacritics("﷽")
        )
        assertEquals(
            stripArabicDiacritics("جل جلالہ"),
            stripArabicDiacritics("ﷻ")
        )
        assertEquals(
            normalizeKeywords(listOf("durood")),
            normalizeKeywords(listOf("ｄｕｒｏｏｄ"))
        )
        assertEquals(
            normalizeKeywords(listOf("salat")),
            normalizeKeywords(listOf("ṣalāt"))
        )
        assertEquals(
            normalizeKeywords(listOf("dua")),
            normalizeKeywords(listOf("duʿā"))
        )
        // ھ is the aspirate letter, never folded to ہ.
        assertFalse(
            stripArabicDiacritics("بھار") ==
                stripArabicDiacritics("بہار")
        )
        val repo = QaRepository(context, db)
        assertEquals(
            repo.tokenize("durood"),
            repo.tokenize("ｄｕｒｏｏｄ")
        )
        assertEquals(
            repo.tokenize("salat"), repo.tokenize("ṣalāt")
        )
    }

    // P4-11: targeting+audience both maps, scheduled
    // label clamp, QaConfig trim. (FCM type casing and
    // isEligibleToShow now/zone are wiring changes with
    // no pure seam; verified by inspection.)
    @Test
    fun parserBothMapsLabelClampConfigTrim() {
        fun doc(data: Map<String, Any?>) =
            AnnouncementParser.parseAnnouncementDocument(
                "r31_doc",
                mapOf("title" to "T", "body" to "B") + data
            )
        // Conflicting maps fail closed, never ignore one.
        assertEquals(
            AnnouncementAudience.UNKNOWN,
            doc(
                mapOf(
                    "targeting" to mapOf("type" to "inactive_days"),
                    "audience" to mapOf("type" to "incomplete_today")
                )
            )?.targetAudience
        )
        // Agreeing maps parse, threshold from audience map.
        val agreeing = doc(
            mapOf(
                "targeting" to mapOf("type" to "inactive_days"),
                "audience" to mapOf(
                    "type" to "inactive_days", "days" to 7
                )
            )
        )
        assertEquals(
            AnnouncementAudience.INACTIVE_DAYS,
            agreeing?.targetAudience
        )
        assertEquals(7, agreeing?.inactiveDaysThreshold)
        // Audience map alone still works.
        assertEquals(
            AnnouncementAudience.INCOMPLETE_DAILY_TARGET,
            doc(
                mapOf(
                    "audience" to mapOf("type" to "incomplete_today")
                )
            )?.targetAudience
        )
        assertEquals(
            "Inactive 1 day",
            scheduledAudienceLabel(
                AnnouncementAudience.INACTIVE_DAYS, 0
            )
        )
        assertEquals(
            "Inactive 365 days",
            scheduledAudienceLabel(
                AnnouncementAudience.INACTIVE_DAYS, 9999
            )
        )
        assertEquals(
            "hello",
            boundedConfigString("  hello  ", "default", 100)
        )
        assertEquals(
            "default",
            boundedConfigString("   ", "default", 100)
        )
    }
}
