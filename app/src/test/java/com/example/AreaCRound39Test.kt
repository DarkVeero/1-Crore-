package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementParser
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.OrderedIdListStore
import com.example.announcements.fcmRetractAnnouncementId
import com.example.data.local.AppDatabase
import com.example.data.local.boundedBookVolumeNumber
import com.example.data.local.normalizeBookVolume
import com.example.data.local.normalizeKeywords
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.ui.components.AskHistoryStore
import com.example.ui.components.AskMode
import com.example.ui.components.trimLinkifiedUrl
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

// Round 39 Area C regression tests (written, not run
// here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound39Test {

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
            "one_crore_scheduled_announcements_prefs",
            "one_crore_announcements_prefs",
            "one_crore_announcement_history_prefs",
            "ask_history_prefs"
        ).forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE)
                .edit().clear().commit()
        }
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun item(
        id: String,
        pending: Boolean = false,
        owner: String = ""
    ) = AnnouncementItem(
        id = id,
        title = "Title $id",
        body = "Body $id",
        startAtMillis = now - 1_000L,
        endAtMillis = now + day,
        updatedAtMillis = now,
        cloudPublished = !pending,
        pendingOwnerUserId = owner
    )

    private fun schedulePrefs() = context.getSharedPreferences(
        "one_crore_scheduled_announcements_prefs",
        Context.MODE_PRIVATE
    )

    // F1: shipped specialization / متوسطہ / دورۃ
    // التجوید / ابتدائیہ / کلیۃ الشریعہ / دورہ حدیث
    // labels are their own darja — never عامہ اول/دوم
    // or تخصص فی الفقہ.
    @Test
    fun shippedSpecificDarjaLabelsParseAndMatch() {
        val books = BookRepository(context, db)
        for (label in listOf(
            "تخصص فی الحدیث", "تخصص فی التفسیر",
            "تخصص فی العلوم العربیۃ", "تخصص فی التوقیت",
            "تخصص فی الفقہ والاقتصاد الاسلامی",
            "تخصص فی الاقتصاد الاسلامی",
            "تخصص فی الاقتصادیات", "تخصص فی الفقہ",
            "متوسطہ سال اول", "متوسطہ سال دوم",
            "دورۃ التجوید والقراۃ سال اول",
            "دورۃ التجوید والقراۃ سال دوم",
            "ابتدائیہ", "کلیۃ الشریعہ", "دورہ حدیث"
        )) {
            assertEquals(label, books.parseDarja("$label کی کتابیں"))
        }
        // Bare تخصص is still the الفقہ shorthand; an
        // unshipped subject is no darja, never الفقہ.
        assertEquals("تخصص فی الفقہ", books.parseDarja("تخصص"))
        assertNull(books.parseDarja("تخصص فی النحو"))
        assertNull(books.parseDarja("specialization in nahw"))
        // English year beside a specialization never
        // reads عامہ.
        assertEquals(
            "تخصص فی الحدیث",
            books.parseDarja("specialization in hadith first year")
        )
        assertEquals(
            "تخصص فی الفقہ",
            books.parseDarja("first year specialization")
        )
        assertNull(books.parseDarja("متوسطہ first year"))
        // Plain سال اول still عامہ اول.
        assertEquals("عامہ اول", books.parseDarja("سال اول"))

        // Stored rows: year="First year" beside the
        // real stage never accepts under عامہ اول.
        val mutawassita = BookEntry(
            title = "English",
            darja = "متوسطہ سال اول",
            yearUr = "متوسطہ سال اول",
            year = "First year"
        )
        assertTrue(
            books.entryDarjaMatches(mutawassita, "متوسطہ سال اول")
        )
        assertFalse(books.entryDarjaMatches(mutawassita, "عامہ اول"))
        val hadith = BookEntry(
            title = "متون الحدیث",
            darja = "تخصص فی الحدیث",
            yearUr = "تخصص فی الحدیث",
            year = "First year"
        )
        assertTrue(books.entryDarjaMatches(hadith, "تخصص فی الحدیث"))
        assertFalse(books.entryDarjaMatches(hadith, "تخصص فی الفقہ"))
        assertFalse(books.entryDarjaMatches(hadith, "عامہ اول"))
        // Blank darja, stage in yearUr: same decision,
        // no fallthrough to the year field.
        val yearUrOnly = hadith.copy(darja = "")
        assertTrue(
            books.entryDarjaMatches(yearUrOnly, "تخصص فی الحدیث")
        )
        assertFalse(books.entryDarjaMatches(yearUrOnly, "عامہ اول"))
        // Non-canonical stored text naming a different
        // known stage decides outright.
        val sadisa = BookEntry(
            title = "Hidayah", darja = "Sadisa", year = "First year"
        )
        assertTrue(books.entryDarjaMatches(sadisa, "عالیہ دوم"))
        assertFalse(books.entryDarjaMatches(sadisa, "عامہ اول"))
        // ابتدائیہ is not عامہ.
        val ibtidaiya = BookEntry(
            title = "Math", darja = "ابتدائیہ", yearUr = "ابتدائیہ"
        )
        assertTrue(books.entryDarjaMatches(ibtidaiya, "ابتدائیہ"))
        assertFalse(books.entryDarjaMatches(ibtidaiya, "عامہ اول"))
    }

    // F2: corrupt store stamp alone blocks adoption of
    // unstamped pending work, through both the clear
    // and the stamp.
    @Test
    fun corruptStoreStampBlocksAdoption() {
        // Unstamped pending item + delete, corrupt
        // store stamp, absent pending stamp.
        AnnouncementScheduleStore.saveAnnouncement(
            context, item("pending_a", pending = true)
        )
        AnnouncementScheduleStore.addPendingDelete(
            context, "delete_a"
        )
        schedulePrefs().edit()
            .putInt("scheduled_store_owner_user_id", 7)
            .commit()
        AnnouncementScheduleStore.stampStoreOwner(context, "newUid")
        val kept = AnnouncementScheduleStore
            .getAllAnnouncements(context)
            .single { it.id == "pending_a" }
        assertEquals("", kept.pendingOwnerUserId)
        assertEquals(
            AnnouncementScheduleStore.CORRUPT_OWNER_STAMP,
            AnnouncementScheduleStore.pendingOwnerUserId(context)
        )
        assertTrue(
            AnnouncementScheduleStore
                .getPendingDeleteOwners(context).isEmpty()
        )
        assertFalse(
            AnnouncementScheduleStore.isItemDispatchableForUser(
                kept, "newUid",
                AnnouncementScheduleStore.storeOwnerUserId(context),
                AnnouncementScheduleStore.pendingOwnerUserId(context)
            )
        )

        // Through the sign-out clear: the sentinel
        // pending stamp survives store removal, so the
        // next account still cannot adopt.
        schedulePrefs().edit().clear().commit()
        AnnouncementScheduleStore.saveAnnouncement(
            context, item("pending_b", pending = true)
        )
        schedulePrefs().edit()
            .putInt("scheduled_store_owner_user_id", 7)
            .commit()
        AnnouncementScheduleStore
            .clearForSignOutOrAccountSwitch(context, "oldUid")
        assertEquals(
            AnnouncementScheduleStore.CORRUPT_OWNER_STAMP,
            AnnouncementScheduleStore.pendingOwnerUserId(context)
        )
        AnnouncementScheduleStore.stampStoreOwner(context, "newUid")
        assertEquals(
            "",
            AnnouncementScheduleStore.getAllAnnouncements(context)
                .single { it.id == "pending_b" }
                .pendingOwnerUserId
        )

        // Genuinely absent stamps still adopt (legacy),
        // and the same uid still adopts its own.
        schedulePrefs().edit().clear().commit()
        AnnouncementScheduleStore.saveAnnouncement(
            context, item("pending_c", pending = true)
        )
        AnnouncementScheduleStore.stampStoreOwner(context, "u1")
        assertEquals(
            "u1",
            AnnouncementScheduleStore.getAllAnnouncements(context)
                .single { it.id == "pending_c" }
                .pendingOwnerUserId
        )
    }

    // F3: invalid-form ids rejected at every entry.
    @Test
    fun invalidFormIdsRejectedEverywhere() {
        for (bad in listOf("a/b", ".", "..", "__x__", " abc ")) {
            assertFalse(
                OrderedIdListStore.isStorableAnnouncementId(bad)
            )
            assertNull(
                AnnouncementParser.parseAnnouncementDocument(
                    bad, mapOf("title" to "T", "body" to "B")
                )
            )
            assertEquals(
                "",
                fcmRetractAnnouncementId(
                    mapOf("announcementId" to bad)
                )
            )
            AnnouncementScheduleStore.addPendingDelete(context, bad)
            AnnouncementScheduleStore.saveAnnouncement(
                context, item(bad)
            )
            AnnouncementHistoryStore.recordAnnouncement(
                context, "u1", item(bad), "shown"
            )
        }
        assertTrue(
            AnnouncementScheduleStore.getPendingDeletes(context)
                .isEmpty()
        )
        assertTrue(
            AnnouncementScheduleStore.getAllAnnouncements(context)
                .isEmpty()
        )
        assertTrue(
            AnnouncementHistoryStore
                .getHistoryNewestFirst(context, "u1").isEmpty()
        )
        // A valid id still flows.
        assertTrue(
            OrderedIdListStore.isStorableAnnouncementId("ann_1")
        )
        AnnouncementScheduleStore.saveAnnouncement(
            context, item("ann_1")
        )
        assertEquals(
            1,
            AnnouncementScheduleStore.getAllAnnouncements(context)
                .size
        )
    }

    // F4: stored reload strict booleans + owner.
    @Test
    fun storedReloadStrictFlagsAndOwner() {
        fun stored(extra: JSONObject.() -> Unit): AnnouncementItem? {
            val obj = JSONObject().apply {
                put("id", "ann_1")
                put("title", "T")
                put("body", "B")
                put("startAtMillis", now - 1_000L)
                put("endAtMillis", now + day)
                extra()
            }
            return AnnouncementItem.fromJsonObject(obj)
        }
        // Malformed cloudPublished fails toward pending.
        val yes = stored {
            put("cloudPublished", "yes")
            put("needsRepush", false)
        }
        assertEquals(false, yes?.cloudPublished)
        assertEquals(true, yes?.needsRepush)
        val zero = stored { put("cloudPublished", 0) }
        assertEquals(false, zero?.cloudPublished)
        assertEquals(true, zero?.needsRepush)
        // Malformed needsRepush is owed, not lost.
        val repush = stored {
            put("cloudPublished", true)
            put("needsRepush", "yes")
        }
        assertEquals(true, repush?.cloudPublished)
        assertEquals(true, repush?.needsRepush)
        // Genuine booleans and absent defaults stand.
        val genuine = stored {
            put("cloudPublished", true)
            put("needsRepush", false)
        }
        assertEquals(true, genuine?.cloudPublished)
        assertEquals(false, genuine?.needsRepush)
        val absent = stored { }
        assertEquals(true, absent?.cloudPublished)
        assertEquals(false, absent?.needsRepush)
        // Numeric owner invents nobody; overlong owner
        // is never truncated into another identity.
        val numericOwner = stored {
            put("cloudPublished", false)
            put("pendingOwnerUserId", 123)
        }
        assertEquals(
            AnnouncementScheduleStore.CORRUPT_OWNER_STAMP,
            numericOwner?.pendingOwnerUserId
        )
        val longOwner = stored {
            put("cloudPublished", false)
            put("pendingOwnerUserId", "u".repeat(600))
        }
        assertEquals(
            AnnouncementScheduleStore.CORRUPT_OWNER_STAMP,
            longOwner?.pendingOwnerUserId
        )
        val realOwner = stored {
            put("cloudPublished", false)
            put("pendingOwnerUserId", "uid_1")
        }
        assertEquals("uid_1", realOwner?.pendingOwnerUserId)
    }

    // F5: garbage-string v2 does not shadow a real v1.
    @Test
    fun askHistoryGarbageV2FallsBackToV1() {
        val prefs = context.getSharedPreferences(
            "ask_history_prefs", Context.MODE_PRIVATE
        )
        prefs.edit()
            .putString("history_v2", "garbage with no records")
            .putString("history_v1", "Q\u0001wazu tareeqa")
            .commit()
        val loaded = AskHistoryStore.load(context)
        assertEquals(1, loaded.size)
        assertEquals("wazu tareeqa", loaded[0].query)
        // Persisting the migrated history keeps v1's
        // entry; the garbage v2 was preserved aside.
        AskHistoryStore.save(context, AskMode.BOOK, "bahar shariat")
        val after = AskHistoryStore.load(context)
        assertEquals(2, after.size)
        assertTrue(after.any { it.query == "wazu tareeqa" })
        // Zero-valid v2 with no v1 still reads empty.
        prefs.edit().clear()
            .putString("history_v2", "garbage")
            .commit()
        assertTrue(AskHistoryStore.load(context).isEmpty())
    }

    // F6: single-volume colon/paren/نمبر forms, query,
    // title and field; plural/tail guards hold.
    @Test
    fun singleVolumeColonParenNumberForms() {
        val books = BookRepository(context, db)
        for (query in listOf(
            "bahar 2: jild", "bahar جلد (2)", "bahar jild (2)",
            "bahar (2) جلد", "bahar (2)جلد", "bahar (2) jild",
            "bahar جلد نمبر 2", "bahar jild number 2",
            "bahar jild no 2"
        )) {
            assertEquals(query, 2, books.requestedVolume(query))
        }
        // Plural/tail guards: counts are not volume 2.
        assertNull(books.requestedVolume("bahar (2) جلدیں"))
        assertNull(books.requestedVolume("bahar 2 jilden"))
        // Title forms.
        for (title in listOf(
            "کتاب جلد (2)", "کتاب (2) جلد", "کتاب (2)جلد",
            "کتاب جلد نمبر 2", "Kitab jild number 2",
            "Kitab 2: jild", "کتاب 2 جلد"
        )) {
            assertEquals(
                title, 2,
                books.volumeNumber(BookEntry(title = title))
            )
        }
        // Field forms + dedup twins.
        assertEquals(2, boundedBookVolumeNumber("جلد نمبر 2"))
        assertEquals(2, boundedBookVolumeNumber("جلد (2)"))
        assertEquals(2, boundedBookVolumeNumber("(2) جلد"))
        assertEquals(2, boundedBookVolumeNumber("2: jild"))
        assertEquals("2", normalizeBookVolume("جلد نمبر 2"))
        assertNull(normalizeBookVolume("9999 جلد"))
        val plain = books.bookDedupKey(
            BookEntry(title = "کتاب جلد 2", volume = "2")
        )
        for (title in listOf(
            "کتاب جلد (2)", "کتاب جلد نمبر 2", "کتاب (2) جلد"
        )) {
            assertEquals(
                title, plain,
                books.bookDedupKey(
                    BookEntry(title = title, volume = "2")
                )
            )
        }
    }

    // F7: digit + set noun forms the set with a count;
    // the digit leaves the fetch tokens; bare set alone
    // forms nothing.
    @Test
    fun digitSetFormsSetWithCount() {
        val books = BookRepository(context, db)
        for (query in listOf(
            "bahar 3 set", "bahar 3 sets", "bahar ۳ سیٹ"
        )) {
            assertTrue(query, books.isSetRequest(query))
            assertEquals(query, 3, books.firstVolumesCount(query))
            assertFalse(
                query, "3" in books.tokenize(query)
            )
        }
        assertFalse(books.isSetRequest("bahar set"))
        assertFalse(books.isSetRequest("set"))
        assertNull(books.reversedSetCount("bahar set"))
        assertEquals(3, books.reversedSetCount("3 sets"))
    }

    // F8: want-words are fetch tokens when they are
    // the whole query; beside content they drop.
    @Test
    fun wantWordsOnlyQueryKeepsFetchTokens() {
        val books = BookRepository(context, db)
        assertEquals(
            listOf("مکمل", "سیٹ"), books.tokenize("مکمل سیٹ")
        )
        assertEquals(
            listOf("mukammal", "set"),
            books.tokenize("mukammal set")
        )
        assertEquals(
            listOf("bahar"), books.tokenize("bahar mukammal set")
        )
        // Round 41 Area C (NEW2): چار حصے is a
        // reversed set count now, so چار drops
        // like its digit twin.
        assertEquals(
            listOf("عربی", "معلم"),
            books.tokenize("عربی کا معلم چار حصے مکمل سیٹ")
        )
    }

    // F9: import length precheck + keyword scan cap.
    @Test
    fun importPrecheckAndKeywordScanCap() {
        val small = JSONArray().apply {
            repeat(3) { put(JSONObject()) }
        }
        assertTrue(
            LocalDataSync.importArrayLengthAcceptable(small, 3)
        )
        assertFalse(
            LocalDataSync.importArrayLengthAcceptable(small, 2_220)
        )
        assertTrue(
            LocalDataSync.importArrayLengthAcceptable(small, 0)
        )
        val huge = JSONArray().apply {
            repeat(LocalDataSync.MAX_IMPORT_ROWS + 1) {
                put(JSONObject())
            }
        }
        assertFalse(
            LocalDataSync.importArrayLengthAcceptable(huge, 0)
        )
        // Over-cap arrays parse to nothing, whole.
        assertTrue(LocalDataSync.parseQaArray(huge).isEmpty())
        assertTrue(LocalDataSync.parseBookArray(huge).isEmpty())
        // Millions of duplicates are not scanned whole:
        // distinct keywords past the scan cap are not
        // read, survivors before it stand.
        val duplicates = List(100_000) { "same" } +
            listOf("late")
        assertEquals(
            listOf("same"), normalizeKeywords(duplicates)
        )
        val withinCap = List(100) { "same" } + listOf("late")
        assertEquals(
            listOf("same", "late"), normalizeKeywords(withinCap)
        )
    }

    // F10: trailing markdown emphasis trims; inner
    // and leading marks stand.
    @Test
    fun linkifyTrailingMarkdownTrims() {
        val url = "https://example.com/a_b"
        assertEquals(url, trimLinkifiedUrl("$url**"))
        assertEquals(url, trimLinkifiedUrl("${url}_"))
        assertEquals(url, trimLinkifiedUrl("$url~"))
        assertEquals(url, trimLinkifiedUrl("$url**_~"))
        assertEquals(
            "https://example.com/a*b",
            trimLinkifiedUrl("https://example.com/a*b")
        )
    }
}
