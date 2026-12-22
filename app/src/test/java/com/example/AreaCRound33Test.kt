package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementHistoryEntry
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementNotificationHelper
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.isValidHttpUrlWithHost
import com.example.data.local.AppDatabase
import com.example.data.local.LocalQaEntity
import com.example.data.local.boundedBookVolumeNumber
import com.example.data.local.normalizeBookVolume
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.qa.QaEntry
import com.example.qa.QaRepository
import com.example.ui.components.isAllowedAskLink
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 33 Area C regression tests (written, not run
// here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound33Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()
    private val day = 86_400_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
        listOf(
            "one_crore_announcement_push_prefs",
            "one_crore_scheduled_announcements_prefs",
            "one_crore_announcement_history_prefs",
            "one_crore_local_data_sha"
        ).forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE)
                .edit().clear().commit()
        }
    }

    @After
    fun tearDown() {
        db.close()
    }

    // P3-1: the exact-title floor judges raw forms per
    // field — a generic-collision skeleton (dard/durood,
    // salam/islam) no longer vouches for the phrase,
    // while the real exact title still finds its entry.
    @Test
    fun exactTitleFloorJudgesRawForms() {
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
        // Collision: dard rides durood's skeleton.
        assertEquals(
            emptyList<String>(),
            search(listOf(general), "dard fazilat")
        )
        // Reverse collision: durood asked, dard stored.
        val dard = entry(
            "dard", "Dard ki fazilat", listOf("drd", "fzlt")
        )
        assertEquals(
            emptyList<String>(),
            search(listOf(dard), "durood fazilat")
        )
        // salam/islam share slm.
        val islam = entry(
            "islam", "Islam Pak", listOf("slm", "pk")
        )
        assertEquals(
            emptyList<String>(),
            search(listOf(islam), "salam pak")
        )
        // The distinctive word itself still finds it.
        assertEquals(
            listOf("islam"),
            search(listOf(islam), "islam pak")
        )
        // Exact title, generic pair and spelling variant
        // all still reach the general entry.
        assertEquals(
            listOf("general"),
            search(listOf(general), "Durood Pak ki fazilat")
        )
        assertEquals(
            listOf("general"),
            search(listOf(general), "durood fazilat")
        )
        assertEquals(
            listOf("general"),
            search(listOf(general), "dorood fazilat")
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

    // P3-2: corrupt-typed prefs read as defaults across
    // Area C — the Home permission flag, the topic flag,
    // scheduled-store owner stamps/items, history, and
    // the local-data SHA (corrupt = absent but flagged
    // for re-download, never stamped over unverified).
    @Test
    fun corruptPrefsReadAsDefaults() {
        val push = context.getSharedPreferences(
            "one_crore_announcement_push_prefs",
            Context.MODE_PRIVATE
        )
        push.edit()
            .putString("post_notifications_permission_requested", "yes")
            .putInt("topic_announcements_subscribed", 1)
            .commit()
        assertFalse(
            AnnouncementNotificationHelper
                .hasAskedNotificationPermissionBefore(context)
        )
        assertFalse(
            AnnouncementNotificationHelper
                .isTopicSubscribedRecorded(context)
        )
        // A valid write overwrites the corrupt value.
        push.edit()
            .putBoolean("post_notifications_permission_requested", true)
            .commit()
        assertTrue(
            AnnouncementNotificationHelper
                .hasAskedNotificationPermissionBefore(context)
        )

        val scheduled = context.getSharedPreferences(
            "one_crore_scheduled_announcements_prefs",
            Context.MODE_PRIVATE
        )
        scheduled.edit()
            .putInt("scheduled_store_owner_user_id", 7)
            .putInt("scheduled_pending_owner_user_id", 8)
            .putInt("scheduled_announcement_items", 9)
            .commit()
        // Round 38 Area C (NEW-7) supersedes the
        // corrupt-reads-as-null expectation for the
        // owner stamps: present-but-corrupt is not
        // absent — the stamps read as the corrupt
        // sentinel (adoption/dispatch fail closed)
        // and the raw is preserved aside.
        assertEquals(
            AnnouncementScheduleStore.CORRUPT_OWNER_STAMP,
            AnnouncementScheduleStore.storeOwnerUserId(context)
        )
        assertEquals(
            AnnouncementScheduleStore.CORRUPT_OWNER_STAMP,
            AnnouncementScheduleStore.pendingOwnerUserId(context)
        )
        assertTrue(
            "scheduled_store_owner_user_id#corrupt_raw" in
                scheduled.all.keys
        )
        assertTrue(
            "scheduled_pending_owner_user_id#corrupt_raw" in
                scheduled.all.keys
        )
        assertEquals(
            emptyList<AnnouncementItem>(),
            AnnouncementScheduleStore.getAllAnnouncements(context)
        )

        val history = context.getSharedPreferences(
            "one_crore_announcement_history_prefs",
            Context.MODE_PRIVATE
        )
        history.edit().putInt("history_items_u1", 3).commit()
        assertEquals(
            emptyList<AnnouncementHistoryEntry>(),
            AnnouncementHistoryStore
                .getHistoryNewestFirst(context, "u1")
        )

        // SHA: corrupt present vs genuinely absent.
        val sha = context.getSharedPreferences(
            "one_crore_local_data_sha", Context.MODE_PRIVATE
        )
        sha.edit().putInt("starter", 42).commit()
        assertNull(LocalDataSync.storedSha256(context, "starter"))
        assertTrue(
            LocalDataSync.hasCorruptStoredSha256(context, "starter")
        )
        assertNull(LocalDataSync.storedSha256(context, "books"))
        assertFalse(
            LocalDataSync.hasCorruptStoredSha256(context, "books")
        )
        sha.edit().putString("books", "  ").commit()
        assertTrue(
            LocalDataSync.hasCorruptStoredSha256(context, "books")
        )
        // rememberSha256 overwrites the corrupt value.
        LocalDataSync.rememberSha256(context, "starter", "ABC123")
        assertEquals(
            "abc123",
            LocalDataSync.storedSha256(context, "starter")
        )
        assertFalse(
            LocalDataSync.hasCorruptStoredSha256(context, "starter")
        )
    }

    // P3-3: hissa/part plurals form a set request like
    // jild does, in every place the volume words live.
    @Test
    fun hissaPartSetRequests() {
        val books = BookRepository(context, db)
        assertTrue(books.isSetRequest("bahar shariat tamam hissay"))
        assertTrue(books.isSetRequest("بہار شریعت تمام حصے"))
        assertTrue(books.isSetRequest("bahar shariat first 3 parts"))
        assertTrue(books.isSetRequest("bahar shariat pehli 3 hissay"))
        assertTrue(books.isSetRequest("bahar shariat tamam parts"))
        assertTrue(books.isSetRequest("bahar shariat saari hissain"))
        // No set word / no volume word: not a set.
        assertFalse(books.isSetRequest("bahar shariat hissa 2"))
        assertFalse(books.isSetRequest("tamam counterpart"))
        assertFalse(books.isSetRequest("bahar shariat tamam"))

        assertEquals(3, books.firstVolumesCount("first 3 parts"))
        assertEquals(3, books.firstVolumesCount("pehli 3 hissay"))
        assertEquals(3, books.firstVolumesCount("3 hissay"))
        assertEquals(3, books.firstVolumesCount("3 parts"))
        assertEquals(3, books.firstVolumesCount("۳ حصے"))
        assertEquals(1, books.firstVolumesCount("pehli hissa"))

        // Set words leave the search tokens.
        assertFalse(
            books.tokenize("bahar shariat tamam hissay")
                .any { it == "hssy" || it == "hissay" }
        )
        assertFalse("prt" in books.tokenize("bahar tamam parts"))
    }

    // P4-1: ordinal-word volumes parse stored and asked.
    @Test
    fun ordinalWordVolumesParse() {
        val books = BookRepository(context, db)
        assertEquals(1, boundedBookVolumeNumber("جلد اول"))
        assertEquals(2, boundedBookVolumeNumber("جلد دوم"))
        assertEquals(5, boundedBookVolumeNumber("حصہ پنجم"))
        assertEquals(6, boundedBookVolumeNumber("جلد السادس"))
        assertEquals("2", normalizeBookVolume("جلد دوم"))

        val first = BookEntry(
            id = "r1", title = "رسائل رضویہ جلد اول",
            volume = "جلد اول"
        )
        val second = BookEntry(
            id = "r2", title = "رسائل رضویہ جلد دوم",
            volume = "جلد دوم"
        )
        assertEquals(1, books.volumeNumber(first))
        assertEquals(2, books.volumeNumber(second))
        // Title-only ordinal; numeric title volume wins
        // over a حصہ ordinal beside it.
        assertEquals(
            2,
            books.volumeNumber(
                BookEntry(title = "رسائل رضویہ جلد دوم")
            )
        )
        assertEquals(
            1,
            books.volumeNumber(
                BookEntry(title = "فتاویٰ رضویہ جلد-1 (حصہ دوم)")
            )
        )
        // Dedup: ordinal and digit spellings are one.
        assertEquals(
            books.bookDedupKey(first),
            books.bookDedupKey(
                BookEntry(title = "رسائل رضویہ جلد 1")
            )
        )
        // Ordering sees the numbers.
        assertEquals(
            listOf("r1", "r2"),
            books.orderSet(listOf(second, first), null)
                .map { it.id }
        )

        assertEquals(1, books.requestedVolume("رسائل رضویہ جلد اول"))
        assertEquals(1, books.requestedVolume("rasail jild awwal"))
        assertEquals(2, books.requestedVolume("rasail jild doum"))
        assertEquals(3, books.requestedVolume("kitab حصہ سوم"))
        // A bare ordinal is a darja word, no volume.
        assertNull(books.requestedVolume("عامہ اول"))
        assertNull(books.requestedVolume("awwal"))
        // "pehli jild" now filters to the first row only.
        assertEquals(
            listOf("r1"),
            books.filterToVolume(
                listOf(first, second),
                books.requestedVolume("pehli jild")
            ).map { it.id }
        )
    }

    // P4-2: a fail-closed malformed end (0) expires in
    // history instead of zombie-keeping forever;
    // open-ended (MAX) and milestones stay.
    @Test
    fun historyMalformedEndExpires() {
        fun entry(
            id: String,
            end: Long,
            start: Long = 0L
        ) = AnnouncementHistoryEntry(
            announcement = AnnouncementItem(
                id = id, title = "T", body = "B",
                startAtMillis = start, endAtMillis = end,
                updatedAtMillis = now - day
            ),
            recordedAtMillis = now - day,
            status = AnnouncementHistoryStore.STATUS_SHOWN
        )
        val merged = AnnouncementHistoryStore
            .mergeWithCloudAnnouncements(
                localEntries = listOf(
                    entry("zombie", end = 0L),
                    entry("open", end = Long.MAX_VALUE),
                    entry("past", end = now - day, start = now - 2 * day),
                    entry("milestone_100000", end = 0L)
                ),
                cloudAnnouncements = null,
                nowMillis = now
            ).map { it.announcement.id }
        assertEquals(
            setOf("open", "milestone_100000"),
            merged.toSet()
        )

        // Cloud-only malformed-end copy never enters.
        val cloudOnly = AnnouncementHistoryStore
            .mergeWithCloudAnnouncements(
                localEntries = emptyList(),
                cloudAnnouncements = listOf(
                    AnnouncementItem(
                        id = "cloud_zombie", title = "T",
                        body = "B", startAtMillis = 0L,
                        endAtMillis = 0L,
                        updatedAtMillis = now - day
                    ),
                    AnnouncementItem(
                        id = "cloud_open", title = "T",
                        body = "B", startAtMillis = now - day,
                        endAtMillis = Long.MAX_VALUE,
                        updatedAtMillis = now - day
                    )
                ),
                nowMillis = now
            ).map { it.announcement.id }
        assertEquals(listOf("cloud_open"), cloudOnly)
    }

    // P4-3: a stale redelivery keeps the previous
    // recordedAt (and copy/status); a newer version
    // still advances it.
    @Test
    fun staleRedeliveryKeepsRecordedAt() {
        AnnouncementHistoryStore.resetForTest(context)
        fun item(title: String, version: Long) =
            AnnouncementItem(
                id = "r33_ann", title = title, body = "B",
                startAtMillis = now - day,
                endAtMillis = now + day,
                updatedAtMillis = version
            )
        // Recorded stamps stay in the past: a future
        // recordedAt clamps to the real now on write
        // (Round 36 Area C C6), so now+60s/now+120s
        // could never read back as written.
        AnnouncementHistoryStore.recordAnnouncement(
            context, "u1", item("New", now),
            AnnouncementHistoryStore.STATUS_SHOWN,
            now - 180_000L
        )
        AnnouncementHistoryStore.recordAnnouncement(
            context, "u1", item("Old", now - day),
            AnnouncementHistoryStore.STATUS_DISMISSED,
            now - 60_000L
        )
        var entry = AnnouncementHistoryStore
            .getHistoryNewestFirst(context, "u1").single()
        assertEquals("New", entry.announcement.title)
        assertEquals(now - 180_000L, entry.recordedAtMillis)
        assertEquals(
            AnnouncementHistoryStore.STATUS_SHOWN, entry.status
        )

        AnnouncementHistoryStore.recordAnnouncement(
            context, "u1", item("Newer", now + day),
            AnnouncementHistoryStore.STATUS_ACTED,
            now - 30_000L
        )
        entry = AnnouncementHistoryStore
            .getHistoryNewestFirst(context, "u1").single()
        assertEquals("Newer", entry.announcement.title)
        assertEquals(now - 30_000L, entry.recordedAtMillis)
    }

    // P4-4: topic rows match a pre-trim / differently
    // cased stored bookName.
    @Test
    fun topicDaoTrimsAndLowersBookName() = runBlocking {
        db.localQaDao().insertAll(
            listOf(
                LocalQaEntity(
                    id = "q1", question = "Q1", answer = "A",
                    bookName = " Hidayah "
                ),
                LocalQaEntity(
                    id = "q2", question = "Q2", answer = "A",
                    bookName = "hidayah"
                ),
                LocalQaEntity(
                    id = "q3", question = "Q3", answer = "A",
                    bookName = "Other"
                )
            )
        )
        assertEquals(
            listOf("q1", "q2"),
            db.localQaDao().getByBookName("Hidayah").map { it.id }
        )
        assertEquals(
            listOf("q1", "q2"),
            db.localQaDao().getByBookName(" hidayah ").map { it.id }
        )
    }

    // P4-5: announcement URL host labels judged like
    // Ask links; strict https/userinfo/port kept.
    @Test
    fun announcementUrlHostLabelsValidated() {
        assertFalse(isValidHttpUrlWithHost("https://a..b/x"))
        assertFalse(isValidHttpUrlWithHost("https://-bad-.com/x"))
        assertFalse(isValidHttpUrlWithHost("https://com/x"))
        assertFalse(isValidHttpUrlWithHost("https://.example.com/x"))
        // Round 43 Area C: trailing root dot accepted
        // (R42 F18), like the Ask validator.
        assertTrue(isValidHttpUrlWithHost("https://example.com./x"))
        assertFalse(isValidHttpUrlWithHost("https://exa_mple.com/x"))
        assertFalse(isValidHttpUrlWithHost("https://example.c/x"))
        assertFalse(
            isValidHttpUrlWithHost("https://example.com\\evil")
        )
        assertFalse(isValidHttpUrlWithHost("http://example.com/x"))
        assertFalse(
            isValidHttpUrlWithHost("https://trusted@example.com/x")
        )
        assertFalse(isValidHttpUrlWithHost("https://example.com:0/x"))
        assertFalse(
            isValidHttpUrlWithHost("https://example.com:99999/x")
        )
        assertTrue(isValidHttpUrlWithHost("https://example.com/x"))
        assertTrue(
            isValidHttpUrlWithHost("https://www.dawateislami.net/x")
        )
        assertTrue(
            isValidHttpUrlWithHost("https://example.com:8443/x")
        )
        // Ask validator unchanged by the shared helper.
        assertTrue(isAllowedAskLink("https://www.akqurbat.com/shop"))
        assertFalse(isAllowedAskLink("https://a..b.com/x"))
        assertFalse(isAllowedAskLink("https://localhost/x"))
    }

    // P4-6: hyphen/underscore join requested-volume
    // forms like the space/colon forms already did.
    @Test
    fun requestedVolumeSeparators() {
        val books = BookRepository(context, db)
        assertEquals(2, books.requestedVolume("bahar 2nd-jild"))
        assertEquals(2, books.requestedVolume("bahar 2-jild"))
        assertEquals(2, books.requestedVolume("bahar part_2"))
        assertEquals(2, books.requestedVolume("bahar 2_jild"))
        assertEquals(2, books.requestedVolume("bahar jild_2"))
        assertEquals(2, books.requestedVolume("bahar 2nd_jild"))
        assertEquals(2, books.requestedVolume("bahar jild-2"))
        // Plural count is still not a volume.
        assertNull(books.requestedVolume("bahar 2-parts"))
        assertNull(books.requestedVolume("counterpart-2"))
    }
}
