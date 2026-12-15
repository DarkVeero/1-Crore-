package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.AnnouncementScheduledDispatcher
import com.example.announcements.MilestoneAnnouncementManager
import com.example.announcements.fcmPauseVersionMillis
import com.example.announcements.fcmSyncRequested
import com.example.data.local.AppDatabase
import com.example.data.local.LocalQaEntity
import com.example.data.local.boundedBookVolumeNumber
import com.example.data.local.normalizeBookVolume
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.qa.QaEntry
import com.example.qa.QaRepository
import com.example.ui.components.AskHistoryStore
import com.example.ui.components.duroodDialogBodyText
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Instant

// Round 32 Area C regression tests (written, not run
// here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound32Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()
    private val day = 86_400_000L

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
        AnnouncementFrequencyStore.resetForTest(context)
    }

    @After
    fun tearDown() {
        db.close()
    }

    // P3-1: stored حصہ/hissa/part volumes parse like jild
    // — filter, ordering and dedup all see the number.
    @Test
    fun storedHissaPartVolumesParse() {
        val books = BookRepository(context, db)
        assertEquals(18, boundedBookVolumeNumber("حصہ 18"))
        assertEquals(3, boundedBookVolumeNumber("hissa 3"))
        assertEquals(2, boundedBookVolumeNumber("Part 2"))
        assertEquals(5, boundedBookVolumeNumber("حصہ ۵"))
        assertNull(boundedBookVolumeNumber("counterpart 2"))
        assertEquals("18", normalizeBookVolume("حصہ 18"))
        // Out-of-range prefixed حصہ drops, never a label.
        assertNull(normalizeBookVolume("حصہ 9999"))

        // Title fallback + invalid-numeric guard.
        assertEquals(
            18,
            books.volumeNumber(BookEntry(title = "Fatawa حصہ 18"))
        )
        assertEquals(
            2,
            books.volumeNumber(BookEntry(title = "Kitab Part 2"))
        )
        assertNull(
            books.volumeNumber(
                BookEntry(
                    title = "Kitab Jild 2",
                    volume = "حصہ 9999"
                )
            )
        )
        // Round 33 Area C (P4-1): حصہ اول is volume 1
        // (ordinal word), the field wins over the title.
        assertEquals(
            1,
            books.volumeNumber(
                BookEntry(title = "Kitab Jild 2", volume = "حصہ اول")
            )
        )

        // Dedup: حصہ-18 and حصہ 18 are one volume.
        assertEquals(
            books.bookDedupKey(BookEntry(title = "Fatawa حصہ-18")),
            books.bookDedupKey(BookEntry(title = "Fatawa حصہ 18"))
        )
        assertEquals(
            books.bookDedupKey(BookEntry(title = "Kitab Part-2")),
            books.bookDedupKey(BookEntry(title = "Kitab part 2"))
        )

        // Ordering: numbered حصہ volumes sort by number,
        // unnumbered last; the duplicate spelling dedups.
        val ordered = books.orderSet(
            listOf(
                BookEntry(id = "h10", title = "Fatawa حصہ 10"),
                BookEntry(id = "h2", title = "Fatawa حصہ 2"),
                BookEntry(id = "plain", title = "Fatawa"),
                BookEntry(id = "h1", title = "Fatawa حصہ 1"),
                BookEntry(id = "h2dup", title = "Fatawa حصہ-2")
            ),
            firstN = null
        ).map { it.id }
        assertEquals(listOf("h1", "h2", "h10", "plain"), ordered)
    }

    // P3-2: a generic-only (or generic + one distinctive)
    // query reaches only the exact-title general entry,
    // never every entry containing both words.
    @Test
    fun genericTokenFloorNeedsExactTitle() {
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
        val duroodEntries = listOf(
            entry(
                "taj", "Durood e Taj ki fazilat",
                listOf("drd", "fzlt", "tj"),
                LocalDataSync.DUROOD_CATEGORY
            ),
            entry(
                "shifa", "Durood e Shifa ki fazilat",
                listOf("drd", "fzlt", "shf"),
                LocalDataSync.DUROOD_CATEGORY
            ),
            entry(
                "general", "Durood Pak ki fazilat",
                listOf("drd", "pk", "fzlt")
            )
        )
        fun search(
            entries: List<QaEntry>,
            query: String
        ) = repo.scoreQaEntries(
            entries, repo.tokenize(query), repo.rawQueryTokens(query)
        ).map { it.first.id }

        assertEquals(
            listOf("general"),
            search(duroodEntries, "durood fazilat")
        )

        val quranEntries = listOf(
            entry(
                "tilawat", "Quran Pak ki tilawat",
                listOf("qrn", "pk", "tlwt")
            ),
            entry(
                "huqooq", "Quran Pak ke huqooq",
                listOf("qrn", "pk", "hqq")
            ),
            entry("exact", "Quran Pak", listOf("qrn", "pk"))
        )
        assertEquals(
            listOf("exact"),
            search(quranEntries, "quran pak")
        )

        // A distinctive fazilat keyword still finds its
        // Durood entry.
        val khwab = entry(
            "khwab", "Durood e Taj",
            listOf("drd", "khwb", "tj"),
            LocalDataSync.DUROOD_CATEGORY
        )
        assertEquals(
            listOf("khwab"),
            search(listOf(khwab), "durood khwab")
        )
    }

    // P3-3: a stale body-carrying redelivery keeps the
    // newer history copy and its status; a newer
    // title-only version still wins and borrows the body.
    @Test
    fun historyStaleRecordKeepsNewer() {
        AnnouncementHistoryStore.resetForTest(context)
        fun item(title: String, body: String, version: Long) =
            AnnouncementItem(
                id = "r32_ann", title = title, body = body,
                startAtMillis = now - day, endAtMillis = now + day,
                updatedAtMillis = version
            )
        AnnouncementHistoryStore.recordAnnouncement(
            context, "u1",
            item("New title", "New body", now),
            AnnouncementHistoryStore.STATUS_SHOWN, now
        )
        // Stale redelivery with its own body + status.
        AnnouncementHistoryStore.recordAnnouncement(
            context, "u1",
            item("Old title", "Old body", now - day),
            AnnouncementHistoryStore.STATUS_DISMISSED, now + 1000L
        )
        var entry = AnnouncementHistoryStore
            .getHistoryNewestFirst(context, "u1").single()
        assertEquals("New title", entry.announcement.title)
        assertEquals("New body", entry.announcement.body)
        assertEquals(
            AnnouncementHistoryStore.STATUS_SHOWN, entry.status
        )

        // Newer title-only version wins, borrows the body,
        // and its status lands.
        AnnouncementHistoryStore.recordAnnouncement(
            context, "u1",
            item("Newer title", "", now + day),
            AnnouncementHistoryStore.STATUS_ACTED, now + 2000L
        )
        entry = AnnouncementHistoryStore
            .getHistoryNewestFirst(context, "u1").single()
        assertEquals("Newer title", entry.announcement.title)
        assertEquals("New body", entry.announcement.body)
        assertEquals(
            AnnouncementHistoryStore.STATUS_ACTED, entry.status
        )
    }

    // P3-4: an incoming books id colliding with a stored
    // notes id (and the reverse) rejects the file; the
    // stored other side is never REPLACE-destroyed.
    @Test
    fun booksNotesImportCollisionRejected() = runBlocking {
        fun manifest(version: Int) = LocalDataSync.ManifestFile(
            url = "https://example.com/starter.json.gz",
            sha256 = "a".repeat(64), bytes = 100, version = version
        )
        val ok = """{"qa":[{"id":"q1","question":"Q","answer":"A"}],
            "notes":[{"id":"n1","title":"Notes One","type":"notes"}],
            "books":[{"id":"b1","title":"Book One","type":"book"}]}"""
        assertTrue(LocalDataSync.importStarterData(db, ok, manifest(13), allowZeroCounts = true)))

        // Incoming BOOK id n1 collides with the stored note.
        val bookCollides = """{"qa":[{"id":"q2","question":"Q","answer":"A"}],
            "notes":[{"id":"n2","title":"Notes Two","type":"notes"}],
            "books":[{"id":"n1","title":"Usurper","type":"book"}]}"""
        assertFalse(
            LocalDataSync.importStarterData(db, bookCollides, manifest(14), allowZeroCounts = true))
        )
        assertEquals(
            "Notes One", db.localBookDao().getById("n1")?.title
        )
        assertEquals(
            "notes", db.localBookDao().getById("n1")?.type
        )

        // Incoming NOTES id b1 collides with the stored book.
        val notesCollide = """{"qa":[{"id":"q3","question":"Q","answer":"A"}],
            "notes":[{"id":"b1","title":"Usurper","type":"notes"}],
            "books":[{"id":"b2","title":"Book Two","type":"book"}]}"""
        assertFalse(
            LocalDataSync.importStarterData(db, notesCollide, manifest(14), allowZeroCounts = true))
        )
        assertEquals(
            "Book One", db.localBookDao().getById("b1")?.title
        )
        assertEquals(
            "book", db.localBookDao().getById("b1")?.type
        )
        // Meta never bumped by either rejected import.
        assertEquals(
            13,
            db.localDataMetaDao()
                .getMeta(LocalDataSync.KEY_STARTER)?.version
        )
    }

    // P3-5: corrupt-typed prefs values read as the
    // default for that read only, on every listed path.
    @Test
    fun corruptPrefsValuesDoNotThrow() {
        val schedulePrefs = context.getSharedPreferences(
            "one_crore_scheduled_announcements_prefs",
            Context.MODE_PRIVATE
        )
        fun corruptDispatched() {
            schedulePrefs.edit()
                .putString("dispatched_push_announcement_ids", "corrupt")
                .commit()
        }

        // was / mark / clear on the dispatched guard.
        corruptDispatched()
        assertFalse(
            AnnouncementScheduleStore
                .wasPushDispatched(context, "a1", now)
        )
        AnnouncementScheduleStore.markPushDispatched(context, "a1", now)
        assertTrue(
            AnnouncementScheduleStore
                .wasPushDispatched(context, "a1", now)
        )
        corruptDispatched()
        AnnouncementScheduleStore.clearPushDispatched(context, "a1")
        assertFalse(
            AnnouncementScheduleStore
                .wasPushDispatched(context, "a1", now)
        )

        // Prune (inside save) + version-for (inside a
        // repeat removal with no stored copy).
        corruptDispatched()
        AnnouncementScheduleStore.saveAnnouncement(
            context,
            AnnouncementItem(
                id = "a2", title = "T", body = "B",
                startAtMillis = now - day, endAtMillis = now + day,
                updatedAtMillis = now
            )
        )
        assertNotNull(
            AnnouncementScheduleStore.getAnnouncementById(context, "a2")
        )
        corruptDispatched()
        AnnouncementScheduleStore.removeAnnouncement(context, "missing")

        // Daily cap load + audience migration flag.
        val frequencyPrefs = context.getSharedPreferences(
            "one_crore_announcements_prefs", Context.MODE_PRIVATE
        )
        frequencyPrefs.edit()
            .putString("configured_max_shows_per_day", "corrupt")
            .commit()
        AnnouncementFrequencyStore.loadPersistedDailyCap(context)
        assertEquals(
            AnnouncementFrequencyStore.DEFAULT_DAILY_CAP,
            AnnouncementFrequencyStore.configuredMaxShowsPerDay
        )
        frequencyPrefs.edit()
            .putString("ann_audience_ctx_migrated_vc7", "corrupt")
            .putString("ann_audience_ctx_u1", "x")
            .commit()
        AnnouncementFrequencyStore.clearCachedAudienceContextsOnce(context)
        assertTrue(
            frequencyPrefs.getBoolean("ann_audience_ctx_migrated_vc7", false)
        )
        assertFalse(frequencyPrefs.contains("ann_audience_ctx_u1"))

        // Milestone completed set.
        context.getSharedPreferences(
            "one_crore_milestone_announcements_prefs",
            Context.MODE_PRIVATE
        ).edit()
            .putString("completed_milestones_u1", "corrupt")
            .commit()
        assertTrue(
            MilestoneAnnouncementManager
                .getCompletedMilestoneIds(context, "u1").isEmpty()
        )

        // Retry counts: corrupt current key is 0, the
        // legacy count still carries the attempt.
        val retryPrefs = context.getSharedPreferences(
            "one_crore_announcement_dispatch_retry",
            Context.MODE_PRIVATE
        )
        retryPrefs.edit().clear().commit()
        val retryKey = AnnouncementScheduledDispatcher
            .encodeRetryKey("r32retry", 123L)
        retryPrefs.edit()
            .putString(retryKey, "corrupt")
            .putInt(
                AnnouncementScheduledDispatcher
                    .legacyRetryKey("r32retry", 123L),
                1
            )
            .commit()
        AnnouncementScheduledDispatcher.scheduleRetryAlarm(
            context, "r32retry", 123L, now
        )
        assertEquals(2, retryPrefs.getInt(retryKey, 0))

        // Ask history: corrupt v2 falls back to v1;
        // corrupt both reads empty.
        val askPrefs = context.getSharedPreferences(
            "ask_history_prefs", Context.MODE_PRIVATE
        )
        askPrefs.edit().clear()
            .putInt("history_v2", 7)
            .putString("history_v1", "Q\u0001wazu tareeqa")
            .commit()
        val loaded = AskHistoryStore.load(context)
        assertEquals(1, loaded.size)
        assertEquals("wazu tareeqa", loaded[0].query)
        askPrefs.edit().putInt("history_v1", 7).commit()
        assertTrue(AskHistoryStore.load(context).isEmpty())
    }

    // P4-1: Urdu plural جلدیں/جلدوں is not the singular
    // first volume; the singular still is.
    @Test
    fun urduPluralJildIsNotFirstVolume() {
        val books = BookRepository(context, db)
        assertNull(books.firstVolumesCount("پہلی جلدیں"))
        assertNull(books.firstVolumesCount("پہلی جلدوں"))
        assertEquals(1, books.firstVolumesCount("پہلی جلد"))
        assertNull(books.firstVolumesCount("pehli jilden"))
        assertEquals(1, books.firstVolumesCount("pehli jild"))
        assertNull(books.firstVolumesCount("first volumes"))
        assertEquals(1, books.firstVolumesCount("first volume"))
    }

    // P4-2: Latin volume words are word-boundaried in
    // the query parse.
    @Test
    fun requestedVolumeWordBoundaries() {
        val books = BookRepository(context, db)
        assertNull(books.requestedVolume("counterpart 2 notes"))
        assertNull(books.requestedVolume("depart 3 notes"))
        assertNull(books.requestedVolume("hissab 2 notes"))
        assertNull(books.requestedVolume("2 parts"))
        assertEquals(2, books.requestedVolume("part 2"))
        assertEquals(2, books.requestedVolume("hissa 2"))
        assertEquals(2, books.requestedVolume("2nd part"))
        assertEquals(2, books.requestedVolume("jild 2"))
    }

    // P4-3: FCM sync flag trims/case-folds; the pause
    // version reads ISO and epoch-seconds forms through
    // the announcement timestamp parser.
    @Test
    fun fcmSiblingFieldsParse() {
        assertTrue(fcmSyncRequested(mapOf("sync" to "true")))
        assertTrue(fcmSyncRequested(mapOf("sync" to " TRUE ")))
        assertTrue(fcmSyncRequested(mapOf("sync" to "True")))
        assertFalse(fcmSyncRequested(mapOf("sync" to "false")))
        assertFalse(fcmSyncRequested(emptyMap()))

        val iso = "2026-12-16T00:00:00Z"
        assertEquals(
            Instant.parse(iso).toEpochMilli(),
            fcmPauseVersionMillis(mapOf("updatedAt" to iso))
        )
        // Epoch seconds (10 digits) scale to millis.
        assertEquals(
            1_700_000_000_000L,
            fcmPauseVersionMillis(
                mapOf("updatedAtMillis" to "1700000000")
            )
        )
        assertEquals(
            1_700_000_000_000L,
            fcmPauseVersionMillis(
                mapOf("updatedAtMillis" to "1700000000000")
            )
        )
        // A malformed primary does not shadow a valid alias.
        assertEquals(
            1_700_000_000_000L,
            fcmPauseVersionMillis(
                mapOf(
                    "updatedAtMillis" to "junk",
                    "updatedAt" to "1700000000"
                )
            )
        )
        assertEquals(0L, fcmPauseVersionMillis(emptyMap()))
    }

    // P4-4: a fazilat-only linked Durood opens on its
    // fazilat text; an Arabic entry keeps its Arabic.
    @Test
    fun fazilatOnlyDuroodOpensWithFazilat() = runBlocking {
        val fazilatOnly = QaEntry(
            id = "d1", title = "Durood e Test",
            answer = "**فضیلت:**\nاس کی فضیلت یہ ہے",
            duroodTextAr = ""
        )
        assertEquals(
            "فضیلت:\nاس کی فضیلت یہ ہے",
            duroodDialogBodyText(fazilatOnly)
        )
        val withArabic = fazilatOnly.copy(
            answer = "فضیلت والا جواب",
            duroodTextAr = "اَللّٰهُمَّ صَلِّ عَلٰى مُحَمَّدٍ"
        )
        assertEquals(
            "اَللّٰهُمَّ صَلِّ عَلٰى مُحَمَّدٍ",
            duroodDialogBodyText(withArabic)
        )

        // The fetch no longer gates fazilat-only entries
        // out; a truly empty entry still reads null.
        db.localQaDao().insertAll(
            listOf(
                LocalQaEntity(
                    id = "d1", question = "Durood e Test",
                    title = "Durood e Test",
                    answer = "**فضیلت:**\nاس کی فضیلت یہ ہے",
                    category = LocalDataSync.DUROOD_CATEGORY,
                    duroodTextAr = ""
                ),
                LocalQaEntity(id = "empty", question = "Q", answer = "")
            )
        )
        val repo = QaRepository(context, db)
        val linked = repo.getById("d1")
        assertNotNull(linked)
        assertTrue(duroodDialogBodyText(linked!!).isNotBlank())
        assertNull(repo.getById("empty"))
    }
}
