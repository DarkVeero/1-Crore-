package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.OrderedIdListStore
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.LocalQaEntity
import com.example.data.local.boundedBookVolumeNumber
import com.example.data.local.isCombinedLikeBookVolume
import com.example.data.local.normalizeBookVolume
import com.example.data.local.titleCombinedBookVolumeNumbers
import com.example.data.local.titleHasCombinedLikeBookVolume
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.ui.components.isAllowedAskLink
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 36 Area C regression tests (written, not run
// here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound36Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
        listOf(
            "one_crore_scheduled_announcements_prefs",
            "one_crore_announcement_history_prefs"
        ).forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE)
                .edit().clear().commit()
        }
    }

    @After
    fun tearDown() {
        db.close()
    }

    // C1: space/tab/newline/CR-padded Durood rows are
    // found by the DAO (SQLite TRIM char set), survive
    // a starter import, and are re-stored canonical.
    @Test
    fun paddedDuroodPreservedCanonical() = runBlocking {
        val dao = db.localQaDao()
        dao.insertAll(
            listOf(
                LocalQaEntity(
                    id = "d1", question = "Durood One",
                    answer = "A", title = "Durood One",
                    category = "\tDurood\n"
                ),
                LocalQaEntity(
                    id = "d2", question = "Durood Two",
                    answer = "A", title = "Durood Two",
                    category = " Durood "
                ),
                LocalQaEntity(
                    id = "d3", question = "Durood Three",
                    answer = "A", title = "Durood Three",
                    category = "\rDurood\t"
                )
            )
        )
        assertEquals(3, dao.getByCategory("Durood").size)
        assertEquals(3, dao.countByCategory("Durood"))
        assertEquals(0, dao.countExcludingCategory("Durood"))

        // type/darja/bookName identity compares too.
        val bookDao = db.localBookDao()
        bookDao.insertAll(
            listOf(
                LocalBookEntity(
                    id = "n1", title = "Notes One",
                    type = "\tnotes\n", darja = "\tSadisa\r",
                    bookName = "\nHidayah\t"
                )
            )
        )
        assertEquals(1, bookDao.getByType("notes").size)
        assertEquals(
            1, bookDao.getByDarja("Sadisa", null, 10).size
        )
        assertEquals(
            listOf("Durood"),
            LocalDataSync.canonicalPreservedQaRows(
                listOf(
                    LocalQaEntity(
                        id = "x", category = "\tDurood\n"
                    )
                )
            ).map { it.category }
        )
        assertEquals(
            "notes" to "Sadisa",
            LocalDataSync.canonicalPreservedBookRows(
                listOf(
                    LocalBookEntity(
                        id = "x", type = "\tNotes\n",
                        darja = " Sadisa "
                    )
                )
            ).first().let { it.type to it.darja }
        )

        val starter = """
            {"qa":[{"id":"q1","question":"Q","answer":"A",
             "category":"Fiqh"}],
             "notes":[{"docId":"n2","title":"Notes Two",
             "type":"notes"}],
             "books":[{"docId":"b1","title":"Book One",
             "type":"book"}]}
        """.trimIndent()
        val file = LocalDataSync.ManifestFile(
            url = "", sha256 = "", bytes = 1, version = 99
        )
        assertTrue(
            LocalDataSync.importStarterData(db, starter, file, allowZeroCounts = true)
        )
        val preserved = dao.getByCategory("Durood")
        assertEquals(
            setOf("d1", "d2", "d3"),
            preserved.map { it.id }.toSet()
        )
        assertTrue(preserved.all { it.category == "Durood" })
    }

    // C2: mixed/decimal/comma/out-of-range combined
    // volumes are unnumbered labels everywhere — never
    // their first number. The all-equal form (3/3, 3-3)
    // is explicitly the single volume 3.
    @Test
    fun unsafeCombinedIsLabelNotFirstNumber() {
        val books = BookRepository(context, db)
        val unsafe = listOf(
            "جلد 3-5/7", "3/1001", "جلد 3/1001",
            "3/4.5", "3,4", "3-4-5"
        )
        unsafe.forEach { raw ->
            assertTrue(raw, isCombinedLikeBookVolume(raw))
            assertNull(raw, boundedBookVolumeNumber(raw))
            // The original label survives import/read.
            assertEquals(raw, normalizeBookVolume(raw))
        }
        assertTrue(
            titleHasCombinedLikeBookVolume("کتاب جلد 3-5/7")
        )
        assertNull(books.requestedVolume("jild 3/4"))
        assertNull(books.requestedVolume("جلد 3-5/7"))
        assertNull(books.requestedVolume("3/4 jild"))
        assertNull(books.firstVolumesCount("pehli 3/4 jild"))

        val fieldUnsafe = BookEntry(
            id = "u", title = "کتاب جلد 5", volume = "3/1001"
        )
        assertNull(books.volumeNumber(fieldUnsafe))
        assertEquals(
            emptySet<Int>(), books.volumeNumbers(fieldUnsafe)
        )
        val titleUnsafe = BookEntry(
            id = "t", title = "کتاب جلد 3-5/7"
        )
        assertNull(books.volumeNumber(titleUnsafe))
        assertEquals(
            emptySet<Int>(), books.volumeNumbers(titleUnsafe)
        )

        // The filter does not keep it as volume 3.
        val single3 = BookEntry(
            id = "s", title = "کتاب", volume = "3"
        )
        assertEquals(
            listOf("s"),
            books.filterToVolume(
                listOf(titleUnsafe, single3), 3
            ).map { it.id }
        )

        // Dedup: whole label keys, no stranded separators.
        assertEquals(
            books.bookDedupKey(
                BookEntry(title = "کتاب جلد 3-5/7")
            ),
            books.bookDedupKey(
                BookEntry(title = "کتاب", volume = "3-5/7")
            )
        )
        assertNotEquals(
            books.bookDedupKey(
                BookEntry(title = "کتاب جلد 3-5/7")
            ),
            books.bookDedupKey(
                BookEntry(title = "کتاب جلد 3")
            )
        )
        assertNotEquals(
            books.bookDedupKey(
                BookEntry(title = "کتاب جلد 3-5/7")
            ),
            books.bookDedupKey(
                BookEntry(title = "کتاب جلد 3/1001")
            )
        )

        // Decision: all-equal names the single volume.
        assertEquals(3, boundedBookVolumeNumber("3/3"))
        assertEquals(3, boundedBookVolumeNumber("3-3"))
        assertEquals(3, boundedBookVolumeNumber("جلد 3 تا 3"))
        assertEquals("3", normalizeBookVolume("3/3"))
        assertEquals(3, books.requestedVolume("jild 3/3"))
        assertEquals(
            3,
            books.volumeNumber(
                BookEntry(title = "کتاب جلد 3/3")
            )
        )
        assertEquals(
            books.bookDedupKey(BookEntry(title = "کتاب جلد 3/3")),
            books.bookDedupKey(BookEntry(title = "کتاب جلد 3"))
        )
    }

    // C3: Arabic volume words are stopwords, set words,
    // reversed-count words and non-name words — in
    // every variant form. Generic جز inside جزیرہ is
    // not a volume word.
    @Test
    fun arabicVolumeWordsEverywhere() {
        val books = BookRepository(context, db)
        val expected = listOf("صحیح", "مسلم")
        assertEquals(expected, books.tokenize("صحيح مسلم مجلد"))
        assertEquals(expected, books.tokenize("صحيح مسلم المجلد"))
        assertEquals(expected, books.tokenize("صحيح مسلم جز"))
        assertEquals(expected, books.tokenize("صحيح مسلم الجزء"))
        assertEquals(expected, books.tokenize("صحيح مسلم الجز"))

        assertTrue(books.isSetRequest("تمام الجزء"))
        assertTrue(books.isSetRequest("تمام جزء"))
        assertTrue(books.isSetRequest("تمام المجلد"))
        assertTrue(books.isSetRequest("تمام مجلد"))
        assertFalse(books.isSetRequest("تمام جزیرہ"))

        assertEquals(3, books.firstVolumesCount("تمام 3 الجزء"))
        assertEquals(3, books.firstVolumesCount("3 مجلد"))
        assertEquals(3, books.firstVolumesCount("3 المجلد"))
        assertEquals(3, books.firstVolumesCount("3 جز"))
        assertEquals(3, books.firstVolumesCount("3 الجز"))
        assertNull(books.firstVolumesCount("3 جزیرے"))

        // nameWordCount: الجزء الثاني are volume words,
        // not name words — the exact name wins the tie.
        val exact = BookEntry(
            id = "exact", title = "مسلم الجزء الثاني",
            bookName = "مسلم الجزء الثاني",
            driveUrl = "https://example.com/a",
            keywords = listOf("مسلم")
        )
        val longer = BookEntry(
            id = "longer", title = "مسلم فقه",
            bookName = "مسلم فقه",
            driveUrl = "https://example.com/b",
            keywords = listOf("مسلم")
        )
        assertEquals(
            listOf("exact", "longer"),
            books.scoreEntries(
                listOf(longer, exact), listOf("مسلم"), null
            ).map { it.first.id }
        )
    }

    // C4: dedup strips the real combined-title forms —
    // جلد-(3/4), bare (1-8), bare 01 تا 08 — gated on a
    // known combined volume naming the same numbers.
    @Test
    fun dedupStripsRealCombinedTitleForms() {
        val books = BookRepository(context, db)
        assertEquals(
            setOf(3, 4),
            titleCombinedBookVolumeNumbers(
                "فتاویٰ امجدیہ جلد-(3/4)"
            )
        )
        val parenTitle = BookEntry(
            id = "p", title = "فتاویٰ امجدیہ جلد-(3/4)"
        )
        assertNull(books.volumeNumber(parenTitle))
        assertEquals(setOf(3, 4), books.volumeNumbers(parenTitle))
        assertEquals(
            books.bookDedupKey(parenTitle),
            books.bookDedupKey(
                BookEntry(title = "فتاویٰ امجدیہ", volume = "3/4")
            )
        )
        assertEquals(
            books.bookDedupKey(parenTitle),
            books.bookDedupKey(
                BookEntry(title = "فتاویٰ امجدیہ جلد 3/4")
            )
        )
        assertEquals(
            books.bookDedupKey(
                BookEntry(title = "فتاویٰ نوریہ جلد-(5/6)")
            ),
            books.bookDedupKey(
                BookEntry(title = "فتاویٰ نوریہ", volume = "5/6")
            )
        )

        assertEquals(
            books.bookDedupKey(
                BookEntry(
                    title = "(1-8)مجموعة الفتاویٰ",
                    volume = "1-8"
                )
            ),
            books.bookDedupKey(
                BookEntry(title = "مجموعة الفتاویٰ جلد 1-8")
            )
        )
        assertNotEquals(
            books.bookDedupKey(
                BookEntry(
                    title = "(1-8)مجموعة الفتاویٰ",
                    volume = "1-8"
                )
            ),
            books.bookDedupKey(
                BookEntry(
                    title = "(9-16)مجموعة الفتاویٰ",
                    volume = "9-16"
                )
            )
        )
        assertEquals(
            books.bookDedupKey(
                BookEntry(
                    title = "جامع الفتاویٰ 01 تا 08",
                    volume = "01 تا 08"
                )
            ),
            books.bookDedupKey(
                BookEntry(title = "جامع الفتاویٰ", volume = "1-8")
            )
        )
        assertNotEquals(
            books.bookDedupKey(
                BookEntry(
                    title = "جامع الفتاویٰ 01 تا 08",
                    volume = "01 تا 08"
                )
            ),
            books.bookDedupKey(
                BookEntry(
                    title = "جامع الفتاویٰ 09 تا 16",
                    volume = "09 تا 16"
                )
            )
        )

        // Bare ranges strip only for a KNOWN combined
        // volume naming the same numbers: an ordinary
        // year span stays, and a bare range with no
        // known combined volume stays.
        assertNotEquals(
            books.bookDedupKey(
                BookEntry(title = "کتاب 2020-2024", volume = "3/4")
            ),
            books.bookDedupKey(
                BookEntry(title = "کتاب", volume = "3/4")
            )
        )
        assertNotEquals(
            books.bookDedupKey(BookEntry(title = "کتاب (1-8)")),
            books.bookDedupKey(BookEntry(title = "کتاب"))
        )
    }

    // C5: Ask/data-file URLs cap at 2048 — rejected /
    // dropped whole, never truncated.
    @Test
    fun urlLengthCaps() {
        val base = "https://example.com/"
        val atCap = base + "a".repeat(2_048 - base.length)
        assertEquals(2_048, atCap.length)
        assertTrue(isAllowedAskLink(atCap))
        assertFalse(isAllowedAskLink(atCap + "a"))

        val huge = "https://example.com/" + "a".repeat(5_000)
        assertEquals("", LocalDataSync.boundedDataUrl(huge))
        assertEquals(atCap, LocalDataSync.boundedDataUrl(atCap))

        val qa = LocalDataSync.parseQaArray(
            JSONArray().put(
                JSONObject()
                    .put("id", "q1")
                    // Blank-core rows reject at import
                    // (Round 42 Area C F4) — a real
                    // question/answer rides along.
                    .put("question", "Q")
                    .put("answer", "A")
                    .put("bookDownloadUrl", huge)
                    .put("bookPageUrl", atCap)
            )
        )
        assertEquals("", qa.single().bookDownloadUrl)
        assertEquals(atCap, qa.single().bookPageUrl)

        val books = LocalDataSync.parseBookArray(
            JSONArray().put(
                JSONObject()
                    .put("docId", "b1")
                    // Blank book title rejects the row.
                    .put("title", "Book")
                    .put("driveUrl", huge)
                    .put("downloadUrl", huge)
                    .put("coverUrl", huge)
            )
        )
        assertEquals("", books.single().driveUrl)
        assertEquals("", books.single().downloadUrl)
        assertEquals("", books.single().coverUrl)

        // Rows stored before the import cap bound on read.
        assertEquals(
            "",
            LocalQaEntity(
                id = "q", bookDownloadUrl = huge,
                bookPageUrl = huge
            ).toQaEntry().bookDownloadUrl
        )
        val legacyBook = LocalBookEntity(
            id = "b", source = "dawateislami",
            downloadUrl = huge, coverUrl = huge
        ).toBookEntry()
        assertEquals("", legacyBook.downloadUrl)
        assertEquals("", legacyBook.coverUrl)
    }

    // C6: announcement prefs cap + dedupe on read,
    // validate history stamp/status, and preserve a
    // present-corrupt raw before any overwrite.
    @Test
    fun announcementPrefsBoundedAndCorruptPreserved() {
        val schedulePrefs = context.getSharedPreferences(
            "one_crore_scheduled_announcements_prefs",
            Context.MODE_PRIVATE
        )
        val historyPrefs = context.getSharedPreferences(
            "one_crore_announcement_history_prefs",
            Context.MODE_PRIVATE
        )
        fun item(id: String, updated: Long = 0L) =
            AnnouncementItem(
                id = id, title = "Title $id", body = "Body",
                startAtMillis = 1_000L,
                updatedAtMillis = updated
            )

        // Schedule: 60 stored + a duplicate id reads
        // back capped at 50, deduped, newest copy wins.
        val arr = JSONArray()
        for (i in 0 until 60) {
            arr.put(item("a$i").toJsonObject())
        }
        arr.put(item("a0", updated = 9_999L).toJsonObject())
        schedulePrefs.edit()
            .putString("scheduled_announcement_items", arr.toString())
            .commit()
        val all = AnnouncementScheduleStore
            .getAllAnnouncements(context)
        assertEquals(50, all.size)
        assertEquals(50, all.map { it.id }.distinct().size)

        // Corrupt schedule: reads empty, raw preserved,
        // and a later save does not destroy the copy.
        schedulePrefs.edit()
            .putString("scheduled_announcement_items", "{not json")
            .commit()
        assertTrue(
            AnnouncementScheduleStore
                .getAllAnnouncements(context).isEmpty()
        )
        assertTrue(
            schedulePrefs.readPreservedCorruptRaw(
                "scheduled_announcement_items"
            )?.contains("{not json") == true
        )
        AnnouncementScheduleStore.saveAnnouncement(
            context, item("fresh")
        )
        assertEquals(
            listOf("fresh"),
            AnnouncementScheduleStore
                .getAllAnnouncements(context).map { it.id }
        )
        assertTrue(
            schedulePrefs.readPreservedCorruptRaw(
                "scheduled_announcement_items"
            )?.contains("{not json") == true
        )

        // Round 42/43 Area C: history/tombstone
        // slots live on segmented v2 keys and a
        // legacy slot merge-migrates into v2 on
        // read — seeding the legacy key left the
        // migrated v2 copy standing behind every
        // later corrupt-legacy write, so the
        // corrupt reads below never read empty.
        // Seed the live v2 keys directly.
        val historyKey =
            AnnouncementHistoryStore.historyKey("user1")
        val tombstoneKey =
            AnnouncementHistoryStore.tombstoneKey("user1")

        // History: 150 stored reads back 100, stamps
        // clamped to now, status whitelisted.
        val now = System.currentTimeMillis()
        val histArr = JSONArray()
        for (i in 0 until 150) {
            histArr.put(
                JSONObject()
                    .put("announcement", item("h$i").toJsonObject())
                    .put(
                        "recordedAtMillis",
                        if (i == 0) Long.MAX_VALUE
                        else now - i * 1_000L
                    )
                    .put(
                        "status",
                        if (i == 1) "x".repeat(5_000) else "shown"
                    )
            )
        }
        historyPrefs.edit()
            .putString(historyKey, histArr.toString())
            .commit()
        val history = AnnouncementHistoryStore
            .getHistoryNewestFirst(context, "user1")
        assertEquals(100, history.size)
        // The MAX stamp clamps to the READ-time now,
        // which is after the captured `now` above —
        // judge against a fresh clock, and far below
        // the stored Long.MAX_VALUE.
        assertTrue(
            history.all {
                it.recordedAtMillis <=
                    System.currentTimeMillis()
            }
        )
        assertTrue(
            history.all {
                it.status in setOf(
                    "shown", "dismissed", "acted",
                    "pushed", "received"
                )
            }
        )
        assertEquals(
            "received",
            history.first { it.announcement.id == "h1" }.status
        )

        // Corrupt history: preserved, then a record
        // lands without destroying the preserved copy.
        historyPrefs.edit()
            .putString(historyKey, "{bad history")
            .commit()
        assertTrue(
            AnnouncementHistoryStore
                .getHistoryNewestFirst(context, "user1")
                .isEmpty()
        )
        AnnouncementHistoryStore.recordAnnouncement(
            context, "user1", item("new1"),
            AnnouncementHistoryStore.STATUS_SHOWN
        )
        assertEquals(
            listOf("new1"),
            AnnouncementHistoryStore
                .getHistoryNewestFirst(context, "user1")
                .map { it.announcement.id }
        )
        assertTrue(
            historyPrefs.readPreservedCorruptRaw(
                historyKey
            )?.contains("{bad history") == true
        )

        // Tombstones: 300 stored reads back newest 200.
        val tombArr = JSONArray()
        for (i in 0 until 300) tombArr.put("t$i")
        historyPrefs.edit()
            .putString(
                tombstoneKey, tombArr.toString()
            ).commit()
        val tombstones = AnnouncementHistoryStore
            .getTombstonedIds(context, "user1")
        assertEquals(200, tombstones.size)
        assertTrue("t299" in tombstones)
        assertFalse("t0" in tombstones)

        // Corrupt tombstones: preserved; the next
        // tombstone write keeps the preserved copy.
        historyPrefs.edit()
            .putString(tombstoneKey, "{bad tomb")
            .commit()
        assertTrue(
            AnnouncementHistoryStore
                .getTombstonedIds(context, "user1").isEmpty()
        )
        AnnouncementHistoryStore.removeAnnouncementById(
            context, "user1", "deleted1"
        )
        assertTrue(
            "deleted1" in AnnouncementHistoryStore
                .getTombstonedIds(context, "user1")
        )
        assertTrue(
            historyPrefs.readPreservedCorruptRaw(
                tombstoneKey
            )?.contains("{bad tomb") == true
        )

        // Pending deletes: 150 stored reads newest 100;
        // corrupt raw preserved across the next add.
        val pendingArr = JSONArray()
        for (i in 0 until 150) pendingArr.put("p$i")
        schedulePrefs.edit()
            .putString(
                "pending_delete_announcement_ids",
                pendingArr.toString()
            ).commit()
        val pending = AnnouncementScheduleStore
            .getPendingDeletes(context)
        assertEquals(100, pending.size)
        assertTrue("p149" in pending)
        assertFalse("p0" in pending)

        schedulePrefs.edit()
            .putString(
                "pending_delete_announcement_ids", "{bad pending"
            ).commit()
        assertTrue(
            AnnouncementScheduleStore
                .getPendingDeletes(context).isEmpty()
        )
        AnnouncementScheduleStore.addPendingDelete(
            context, "p-new"
        )
        assertTrue(
            "p-new" in AnnouncementScheduleStore
                .getPendingDeletes(context)
        )
        assertTrue(
            schedulePrefs.readPreservedCorruptRaw(
                "pending_delete_announcement_ids"
            )?.contains("{bad pending") == true
        )

        // OrderedIdListStore itself: dedupe keeps the
        // newest position, non-strings drop, cap holds.
        val prefs = context.getSharedPreferences(
            "one_crore_announcement_history_prefs",
            Context.MODE_PRIVATE
        )
        prefs.edit().putString(
            "ordered_test",
            JSONArray()
                .put("a").put(123).put("b").put("a")
                .put("c").toString()
        ).commit()
        assertEquals(
            listOf("b", "a", "c"),
            OrderedIdListStore.read(prefs, "ordered_test", 10)
        )
        assertEquals(
            listOf("a", "c"),
            OrderedIdListStore.read(prefs, "ordered_test", 2)
        )
    }
}
