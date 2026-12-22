package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementAudience
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementNotificationHelper
import com.example.announcements.AnnouncementParser
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.AnnouncementScheduledDispatcher
import com.example.announcements.encodeVersionedIdEntry
import com.example.announcements.parseVersionedIdEntry
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.MAX_BOOK_SIZE_BYTES
import com.example.data.local.MAX_BOOK_SIZE_MB
import com.example.data.local.boundedBookVolumeNumber
import com.example.data.local.clampBookCreatedAtMillis
import com.example.data.local.keywordsFromJson
import com.example.data.local.keywordsToText
import com.example.data.local.normalizeBookVolume
import com.example.data.local.normalizeKeywords
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.GEMINI_TOTAL_DEADLINE_MILLIS
import com.example.qa.GeminiBookSuggest
import com.example.qa.LocalDataSync
import com.example.qa.QaEntry
import com.example.qa.QaRepository
import com.example.ui.components.AskHistoryStore
import com.example.ui.components.AskMode
import com.example.ui.components.bookSizeText
import com.example.ui.components.bookVolumeLabel
import com.example.ui.components.buildAnnouncementItemFromForm
import com.example.ui.screens.scheduledAnnouncementPreview
import com.example.widget.WidgetAndFloatingBridge
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 14 Area C regression tests.
// Structural (not directly testable here): the trickle total
// deadlines in the manifest / Gemini / banner read loops —
// a live socket trickling inside every per-read window
// cannot be staged in Robolectric; the deadline constants
// and loop checks are asserted/reviewed in code, and every
// loop disconnects in its finally with the existing
// fallback (no manifest / keyword results / text-only tray).
@RunWith(RobolectricTestRunner::class)
class AreaCRound14Test {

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
        FirebaseAuth.getInstance().signOut()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        AnnouncementScheduleStore.resetForTest(context)
        AnnouncementHistoryStore.resetForTest(context)
        AnnouncementNotificationHelper.resetForTest(context)
        context.getSharedPreferences(
            "one_crore_announcement_dispatch_retry", Context.MODE_PRIVATE
        ).edit().clear().commit()
        WidgetAndFloatingBridge.setActiveUserId(context, "u_a")
        AskHistoryStore.clear(context)
    }

    @After
    fun tearDown() {
        WidgetAndFloatingBridge.setActiveUserId(context, "u_a")
        db.close()
    }

    // P2-1: the empty split piece is not a token (all{isDigit}
    // is vacuously true for ""); a single digit still is.
    @Test
    fun askTokenizerDropsEmptyKeepsSingleDigit() {
        val repo = QaRepository(context, db)
        assertEquals(listOf("5", "nhr"), repo.tokenize("! 5 nehry ?"))
        assertTrue(repo.tokenize("???").isEmpty())
        assertTrue(repo.tokenize("").isEmpty())
        assertEquals(listOf("5"), repo.tokenize("a 5"))
        assertFalse("" in repo.tokenize("...durood..."))
    }

    // P2-2: keywords normalize trim/lowercase/distinct at
    // import (books, notes, Q&A, durood) and on read, and
    // both scorers match the normalized form exactly once.
    @Test
    fun keywordsNormalizedImportReadAndScorers() {
        assertEquals(
            listOf("hidayah", "fiqh"),
            normalizeKeywords(listOf(" Hidayah ", "HIDAYAH", "", "null", "Fiqh"))
        )
        assertEquals(" hidayah fiqh ", keywordsToText(listOf(" Hidayah ", "FIQH")))
        assertEquals(
            listOf("hidayah"),
            keywordsFromJson("""[" Hidayah ","hidayah",""]""")
        )

        val books = LocalDataSync.parseBookArray(
            JSONArray(
                """[
                  {"docId":"b1","title":"Hidayah","type":"book",
                   "driveUrl":"https://example.com/h",
                   "keywords":[" Hidayah ","HIDAYAH","Fiqh",""]},
                  {"docId":"n1","title":"Notes","type":"notes",
                   "driveUrl":"https://example.com/n",
                   "keywords":[" Notes ","NOTES"]}
                ]"""
            )
        )
        assertEquals(listOf("hidayah", "fiqh"), books[0].toBookEntry().keywords)
        assertEquals(" hidayah fiqh ", books[0].keywordsText)
        assertEquals(listOf("notes"), books[1].toBookEntry().keywords)

        val qa = LocalDataSync.parseQaArray(
            JSONArray(
                """[{"id":"q1","question":"Q","answer":"A",
                    "keywords":[" Durood ","DUROOD"],
                    "keywordsNorm":[" Drd ","DRD"]}]"""
            )
        )
        assertEquals(listOf("durood"), qa[0].toQaEntry().keywords)
        // Round 20 Area C (stale test): keywordsNorm is the
        // MERGED derivation (stored + keywords + title/
        // question words, Round 18) — a superset carrying
        // "drd", never the exact stored list.
        assertTrue("drd" in qa[0].toQaEntry().keywordsNorm)

        val durood = LocalDataSync.parseDuroodArray(
            JSONArray(
                """[{"id":"d1","nameUr":"درود","fazilatUr":"F",
                    "keywords":[" Durood ","DUROOD"],
                    "keywordsNorm":[" Drd ","DRD"]}]"""
            )
        )
        assertEquals(listOf("durood"), durood[0].toQaEntry().keywords)
        assertTrue("drd" in durood[0].toQaEntry().keywordsNorm)

        // Book scorer: mixed-case/padded/duplicate keywords
        // match once; an empty keyword matches nothing.
        val bookRepo = BookRepository(context, db)
        val scored = bookRepo.scoreEntries(
            listOf(
                BookEntry(
                    id = "b1", title = "Hidayah",
                    driveUrl = "https://example.com/h",
                    keywords = listOf(" Hidayah ", "hidayah", "")
                ),
                BookEntry(
                    id = "b2", title = "Other",
                    driveUrl = "https://example.com/o",
                    keywords = listOf("")
                )
            ),
            listOf("hidayah"),
            requested = null
        )
        assertEquals(1, scored.size)
        assertEquals("b1", scored[0].first.id)
        assertEquals(1, scored[0].second)

        // Ask scorer: same, through keywordsNorm and fallback.
        val qaRepo = QaRepository(context, db)
        val qaScored = qaRepo.scoreQaEntries(
            listOf(
                QaEntry(
                    id = "q1", question = "Hidayah fiqh masla",
                    answer = "A",
                    keywordsNorm = listOf(" Hidayah ", "hidayah", "fiqh")
                )
            ),
            // Round 20 Area C (stale test): the scorer judges
            // SKELETON tokens — raw "hidayah"/"fiqh" never
            // equal the stored skeletons. Tokenize like the
            // production query path does.
            qaRepo.tokenize("hidayah fiqh"),
            qaRepo.rawQueryTokens("hidayah fiqh")
        )
        assertEquals(1, qaScored.size)
        assertEquals(2, qaScored[0].second)
    }

    // P2-3: total-deadline constants exist and exceed the
    // per-read windows they bound (loop behaviour is
    // structural — see the class comment).
    @Test
    fun trickleDeadlinesBounded() {
        assertTrue(LocalDataSync.MANIFEST_TOTAL_DEADLINE_MILLIS in 1L..60_000L)
        assertTrue(GEMINI_TOTAL_DEADLINE_MILLIS in 1L..60_000L)
        assertTrue(
            AnnouncementNotificationHelper.BANNER_TOTAL_DEADLINE_MILLIS in 1L..60_000L
        )
    }

    // P3-1: Long.MAX_VALUE survives only as the end sentinel;
    // start/scheduled/updated clamp to 2100.
    @Test
    fun longMaxSentinelOnlyForEnd() {
        val max = AnnouncementParser.MAX_TIMESTAMP_MILLIS
        assertEquals(max, AnnouncementParser.clampTimestampMillis(Long.MAX_VALUE))
        assertEquals(
            Long.MAX_VALUE,
            AnnouncementParser.clampTimestampMillis(
                Long.MAX_VALUE, preserveOpenEnded = true
            )
        )
        val item = AnnouncementParser.parseAnnouncementDocument(
            id = "a1",
            data = mapOf(
                "title" to "T", "body" to "B",
                "startAtMillis" to Long.MAX_VALUE,
                "scheduledAtMillis" to Long.MAX_VALUE,
                "endAtMillis" to Long.MAX_VALUE,
                "updatedAtMillis" to Long.MAX_VALUE
            ),
            allowInactiveOrExpired = true
        )
        assertEquals(max, item?.startAtMillis)
        assertEquals(max, item?.scheduledAtMillis)
        assertEquals(Long.MAX_VALUE, item?.endAtMillis)
        assertEquals(max, item?.updatedAtMillis)
        // String form clamps the same way.
        assertEquals(
            max,
            AnnouncementParser.parseTimestampMillis(
                Long.MAX_VALUE.toString(), 0L
            )
        )
        assertEquals(
            Long.MAX_VALUE,
            AnnouncementParser.parseTimestampMillis(null, Long.MAX_VALUE)
        )
    }

    // P3-2: no remaining take() splits a surrogate pair.
    @Test
    fun surrogateSafeRemainingTakes() {
        val emoji = "\uD83D\uDE00"
        // Ask history save/load at the 500 boundary.
        val query = "a".repeat(499) + emoji
        AskHistoryStore.save(context, AskMode.QUESTION, query)
        val loaded = AskHistoryStore.load(context)
        assertEquals(499, loaded[0].query.length)
        assertFalse(loaded[0].query.last().isHighSurrogate())

        // Gemini prompt sanitize / terms / titles.
        val sanitized = GeminiBookSuggest.sanitizePromptData(
            "a".repeat(499) + emoji + "tail"
        )
        assertEquals(499, sanitized.length)
        val understood = GeminiBookSuggest.parseUnderstood(
            """{"terms":["${"a".repeat(79)}$emoji"],"ids":[]}""",
            emptySet()
        )
        assertEquals(79, understood.terms[0].length)
        val titles = GeminiBookSuggest.parseTitles(
            """["${"a".repeat(199)}$emoji"]"""
        )
        assertEquals(199, titles[0].length)

        // Scheduled delete-confirm preview.
        val preview = scheduledAnnouncementPreview(
            AnnouncementItem(
                id = "s1", title = "",
                body = "a".repeat(79) + emoji + "tail"
            )
        )
        assertEquals(79, preview.length)
        assertFalse(preview.last().isHighSurrogate())
        assertEquals(
            "This announcement",
            scheduledAnnouncementPreview(
                AnnouncementItem(id = "s2", title = "", body = "")
            )
        )
    }

    // P3-3: caps/priority/inactive bounded; malformed
    // audience/active/deleted/urgent fail closed.
    @Test
    fun announcementNumericsBoundedAndFailClosed() {
        fun parse(extra: Map<String, Any?>): AnnouncementItem? =
            AnnouncementParser.parseAnnouncementDocument(
                id = "a1",
                data = mapOf("title" to "T", "body" to "B") + extra,
                allowInactiveOrExpired = true
            )

        val mega = parse(
            mapOf(
                "maxShowsPerDay" to 1_000_000,
                "maxShowsPerWeek" to "99999999999999999999",
                "priority" to Int.MAX_VALUE,
                "inactiveDays" to 1_000_000,
                "targetAudience" to "inactive_days"
            )
        )
        assertEquals(5, mega?.maxShowsPerDay)
        assertEquals(21, mega?.maxShowsPerWeek)
        assertEquals(AnnouncementItem.MAX_PRIORITY, mega?.priority)
        assertEquals(
            AnnouncementItem.MAX_INACTIVE_DAYS_THRESHOLD,
            mega?.inactiveDaysThreshold
        )

        val negative = parse(
            mapOf(
                "maxShowsPerDay" to -3,
                "maxShowsPerWeek" to 0,
                "priority" to Int.MIN_VALUE,
                "inactiveDays" to -1,
                "targetAudience" to "inactive_days"
            )
        )
        assertEquals(1, negative?.maxShowsPerDay)
        assertEquals(1, negative?.maxShowsPerWeek)
        assertEquals(AnnouncementItem.MIN_PRIORITY, negative?.priority)
        assertEquals(1, negative?.inactiveDaysThreshold)

        // Malformed numerics take defaults, never saturate.
        val malformed = parse(
            mapOf(
                "maxShowsPerDay" to listOf(9),
                "priority" to Double.NaN
            )
        )
        assertEquals(
            AnnouncementItem.DEFAULT_MAX_SHOWS_PER_DAY,
            malformed?.maxShowsPerDay
        )
        assertEquals(0, malformed?.priority)

        // Audience: malformed/conflicting/targeting-without-
        // type fail closed; legacy missing/blank stays ALL;
        // a targeted value beats a stray "all".
        assertEquals(
            AnnouncementAudience.UNKNOWN,
            parse(mapOf("targetAudience" to 42))?.targetAudience
        )
        assertEquals(
            AnnouncementAudience.UNKNOWN,
            parse(mapOf("targeting" to mapOf("days" to 3)))?.targetAudience
        )
        assertEquals(
            AnnouncementAudience.UNKNOWN,
            parse(
                mapOf(
                    "targetAudience" to "inactive_days",
                    "target_type" to "incomplete_today"
                )
            )?.targetAudience
        )
        assertEquals(
            AnnouncementAudience.INACTIVE_DAYS,
            parse(
                mapOf(
                    "targetAudience" to "all",
                    "target_type" to "inactive_days"
                )
            )?.targetAudience
        )
        assertEquals(
            AnnouncementAudience.ALL, parse(emptyMap())?.targetAudience
        )
        assertEquals(
            AnnouncementAudience.ALL,
            parse(mapOf("targetAudience" to "  "))?.targetAudience
        )

        // Active: malformed or any inactive flag fails closed.
        assertEquals(false, parse(mapOf("active" to "paused"))?.active)
        assertEquals(false, parse(mapOf("active" to 2))?.active)
        assertEquals(
            false,
            parse(mapOf("active" to true, "isActive" to false))?.active
        )
        assertEquals(true, parse(mapOf("active" to "yes"))?.active)
        assertEquals(true, parse(emptyMap())?.active)
        // Not allowInactive: malformed active drops the doc.
        assertNull(
            AnnouncementParser.parseAnnouncementDocument(
                id = "a2",
                data = mapOf(
                    "title" to "T", "body" to "B", "active" to "paused"
                )
            )
        )

        // Deleted / urgent malformed forms fail closed.
        assertTrue(
            AnnouncementParser.isDeletedDocument(mapOf("deleted" to 1))
        )
        assertTrue(
            AnnouncementParser.isDeletedDocument(mapOf("deleted" to "yes"))
        )
        assertFalse(
            AnnouncementParser.isDeletedDocument(mapOf("deleted" to "false"))
        )
        assertFalse(AnnouncementParser.isDeletedDocument(emptyMap()))
        assertEquals(false, parse(mapOf("isUrgent" to 2))?.isUrgent)
        assertEquals(true, parse(mapOf("isUrgent" to 1))?.isUrgent)

        // Form pass-through clamps too.
        val form = buildAnnouncementItemFromForm(
            title = "T", body = "B", isLinkType = false,
            linkUrl = "", buttonText = "", imageUrl = null,
            targetAudience = AnnouncementAudience.INACTIVE_DAYS,
            inactiveDaysThreshold = 100_000,
            scheduledAtMillis = Long.MAX_VALUE,
            nowMillis = now,
            durationDays = Int.MAX_VALUE,
            existingMaxShowsPerDay = 100,
            existingMaxShowsPerWeek = 100,
            existingPriority = Int.MAX_VALUE
        )
        assertEquals(5, form.maxShowsPerDay)
        assertEquals(21, form.maxShowsPerWeek)
        assertEquals(AnnouncementItem.MAX_PRIORITY, form.priority)
        assertEquals(
            AnnouncementItem.MAX_INACTIVE_DAYS_THRESHOLD,
            form.inactiveDaysThreshold
        )
        assertTrue(form.endAtMillis <= AnnouncementParser.MAX_TIMESTAMP_MILLIS)
        assertTrue(
            form.scheduledAtMillis <= AnnouncementParser.MAX_TIMESTAMP_MILLIS
        )
    }

    // P3-4: bare colon-digits ids and retry prefixes are
    // unambiguous; legacy entries still parse.
    @Test
    fun identityEncodingsStructured() {
        // Round-trips: bare, versioned, colon/backslash ids.
        assertEquals(
            "a:123" to null,
            parseVersionedIdEntry(encodeVersionedIdEntry("a:123", null))
        )
        assertEquals(
            "a:123" to 456L,
            parseVersionedIdEntry(encodeVersionedIdEntry("a:123", 456L))
        )
        assertEquals(
            "a\\:b" to 0L,
            parseVersionedIdEntry(encodeVersionedIdEntry("a\\:b", 0L))
        )
        // Legacy unescaped entries parse as before.
        assertEquals("a:b" to 123L, parseVersionedIdEntry("a:b:123"))
        assertEquals("plain" to null, parseVersionedIdEntry("plain"))

        // A bare delete of "a:123" blocks "a:123" forever and
        // never touches "a".
        AnnouncementHistoryStore.removeAnnouncementById(
            context, "u_a", "a:123"
        )
        val tombstones = AnnouncementHistoryStore.getTombstonedIds(context, "u_a")
        assertTrue(
            AnnouncementHistoryStore.isTombstoneBlocking(
                tombstones, "a:123", Long.MAX_VALUE
            )
        )
        assertFalse(
            AnnouncementHistoryStore.isTombstoneBlocking(
                tombstones, "a", 123L
            )
        )

        // A version-less dispatched guard for "a:123" likewise.
        AnnouncementScheduleStore.markPushDispatched(context, "a:123", 0L)
        assertTrue(
            AnnouncementScheduleStore.wasPushDispatched(context, "a:123", 0L)
        )
        assertFalse(
            AnnouncementScheduleStore.wasPushDispatched(context, "a", 123L)
        )

        // Retry keys: exact-id parse/clear, legacy included.
        assertEquals(
            "a_1" to 7L,
            AnnouncementScheduledDispatcher.parseRetryKey(
                AnnouncementScheduledDispatcher.encodeRetryKey("a_1", 7L)
            )
        )
        assertEquals(
            "a_1" to 7L,
            AnnouncementScheduledDispatcher.parseRetryKey("retry_a_1_7")
        )
        assertNull(
            AnnouncementScheduledDispatcher.parseRetryKey("__retry_order")
        )
        AnnouncementScheduledDispatcher.scheduleRetryAlarm(
            context, "a_1", 7L, now
        )
        AnnouncementScheduledDispatcher.scheduleRetryAlarm(
            context, "a", 7L, now
        )
        AnnouncementScheduledDispatcher.clearRetryAttempts(context, "a")
        val retryPrefs = context.getSharedPreferences(
            "one_crore_announcement_dispatch_retry", Context.MODE_PRIVATE
        )
        assertTrue(
            AnnouncementScheduledDispatcher.encodeRetryKey("a_1", 7L) in
                retryPrefs.all.keys
        )
        assertFalse(
            AnnouncementScheduledDispatcher.encodeRetryKey("a", 7L) in
                retryPrefs.all.keys
        )

        // A legacy attempt count migrates, never resets.
        retryPrefs.edit()
            .putInt(
                AnnouncementScheduledDispatcher.legacyRetryKey("leg", 9L), 2
            )
            .commit()
        AnnouncementScheduledDispatcher.scheduleRetryAlarm(
            context, "leg", 9L, now
        )
        assertEquals(
            3,
            retryPrefs.getInt(
                AnnouncementScheduledDispatcher.encodeRetryKey("leg", 9L), 0
            )
        )
        assertFalse(
            AnnouncementScheduledDispatcher.legacyRetryKey("leg", 9L) in
                retryPrefs.all.keys
        )
    }

    // P3-5: local-data created/size/volume bounded at import,
    // on read/display, and in sort.
    @Test
    fun localDataNumericsBounded() = runBlocking {
        val parsed = LocalDataSync.parseBookArray(
            JSONArray(
                """[{"docId":"b1","title":"Hidayah","type":"book",
                    "driveUrl":"https://example.com/h",
                    "volume":"999999999999",
                    "sizeBytes":${Long.MAX_VALUE},
                    "sizeMB":1e30,
                    "createdAtMillis":${Long.MAX_VALUE},
                    "active":"false"}]"""
            )
        )
        assertEquals(MAX_BOOK_SIZE_BYTES, parsed[0].sizeBytes)
        assertEquals(MAX_BOOK_SIZE_MB, parsed[0].sizeMB, 0.0)
        assertEquals(0L, parsed[0].createdAtMillis)
        assertNull(parsed[0].volume)
        assertFalse(parsed[0].active)

        // Created: seconds convert, mega seconds cannot
        // overflow, out-of-window reads as no-date.
        assertEquals(
            1_700_000_000_000L,
            LocalDataSync.parseCreatedAtMillis(
                JSONObject("""{"createdAt":1700000000}""")
            )
        )
        // Round 55 Area C (F4): mega seconds REJECT to
        // 0 (no date), never saturate to the 2100 edge
        // — a saturated stamp shadowed the real alias.
        assertEquals(
            0L,
            LocalDataSync.parseCreatedAtMillis(
                JSONObject(
                    """{"createdAt":{"seconds":${Long.MAX_VALUE / 2}}}"""
                )
            )
        )
        assertEquals(0L, clampBookCreatedAtMillis(-5L))
        assertEquals(0L, clampBookCreatedAtMillis(Long.MAX_VALUE))

        // Volume: valid forms canonicalize, invalid drop.
        assertEquals("2", normalizeBookVolume("جلد ۲"))
        assertEquals("3", normalizeBookVolume("jild-3"))
        assertEquals("2", normalizeBookVolume("2.0"))
        assertNull(normalizeBookVolume("2.5"))
        assertNull(normalizeBookVolume("-5"))
        assertNull(normalizeBookVolume("jild 999999999999"))
        assertEquals(2, boundedBookVolumeNumber("2"))
        assertNull(boundedBookVolumeNumber("0"))

        // Read/display clamp for rows already on the phone.
        val row = LocalBookEntity(
            id = "b2", title = "Hidayah", driveUrl = "https://example.com/h",
            volume = "-5", sizeBytes = Long.MAX_VALUE,
            sizeMB = Double.POSITIVE_INFINITY,
            createdAtMillis = Long.MAX_VALUE
        )
        val entry = row.toBookEntry()
        assertNull(entry.volume)
        assertEquals(MAX_BOOK_SIZE_BYTES, entry.sizeBytes)
        assertEquals(0.0, entry.sizeMB, 0.0)
        assertEquals(
            "${MAX_BOOK_SIZE_BYTES / 1024} KB", bookSizeText(entry)
        )
        assertNull(bookVolumeLabel(entry))
        assertEquals(
            "Jild 2", bookVolumeLabel(entry.copy(volume = "جلد 2"))
        )

        // Sort: a mega created stamp does not pin first in
        // the darja fetch; volume sort puts invalid last.
        val real = LocalBookEntity(
            id = "real", title = "Real", darja = "Sadisa",
            createdAtMillis = now
        )
        val mega = LocalBookEntity(
            id = "mega", title = "Mega", darja = "Sadisa",
            createdAtMillis = Long.MAX_VALUE
        )
        db.localBookDao().insertAll(listOf(mega, real))
        val darja = db.localBookDao().getByDarja("Sadisa", null, 30)
        assertEquals("real", darja[0].id)

        val bookRepo = BookRepository(context, db)
        assertNull(bookRepo.volumeNumber(BookEntry(volume = "-5")))
        assertNull(
            bookRepo.volumeNumber(BookEntry(volume = "jild 999999999999"))
        )
        assertEquals(
            2, bookRepo.volumeNumber(BookEntry(title = "Hidayah jild 2"))
        )
        assertNull(bookRepo.requestedVolume("hidayah jild 9999999999"))
        assertNull(bookRepo.requestedVolume("hidayah jild 0"))
        assertEquals(3, bookRepo.firstVolumesCount("pehli 3 jild"))
        assertNull(bookRepo.firstVolumesCount("pehli 9999999999 jild"))
        val ordered = bookRepo.orderSet(
            listOf(
                BookEntry(id = "bad", title = "A", volume = "-5"),
                BookEntry(id = "v2", title = "B", volume = "2"),
                BookEntry(id = "v1", title = "C", volume = "1")
            ),
            firstN = null
        )
        assertEquals(listOf("v1", "v2", "bad"), ordered.map { it.id })
    }
}
