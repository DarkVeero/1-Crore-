package com.example

import android.content.Context
import android.content.Intent
import androidx.compose.ui.text.LinkAnnotation
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementNotificationHelper
import com.example.announcements.AnnouncementParser
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.OrderedIdListStore
import com.example.announcements.fcmRetractAnnouncementId
import com.example.announcements.httpsUrlForOpening
import com.example.announcements.isValidHttpUrlWithHost
import com.example.announcements.percentEncodeNonAsciiUrlSuffix
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.LocalDataMetaEntity
import com.example.data.local.boundedBookVolumeNumber
import com.example.data.local.combinedBookVolumeNumbers
import com.example.data.local.isCombinedLikeBookVolume
import com.example.data.local.normalizeBookVolume
import com.example.data.local.ordinalPairBookVolumeNumbers
import com.example.data.local.titleHasCombinedLikeBookVolume
import com.example.data.local.unsafeCombinedBookVolumeKey
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.ui.components.AskHistoryStore
import com.example.ui.components.AskMode
import com.example.ui.components.buildLinkifiedAnnouncementBody
import com.example.ui.components.isAllowedAskLink
import kotlinx.coroutines.runBlocking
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

// Round 40 Area C regression tests (written, not run
// here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound40Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()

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

    private fun schedulePrefs() = context.getSharedPreferences(
        "one_crore_scheduled_announcements_prefs",
        Context.MODE_PRIVATE
    )

    // NEW1: shipped darja synonym phrases parse to
    // their canonical stage, before generic triggers.
    @Test
    fun shippedDarjaSynonymsParseCanonical() {
        val books = BookRepository(context, db)
        assertEquals(
            "عالمیہ دوم",
            books.parseDarja("عالمیہ ثانیہ کی کتابیں")
        )
        assertEquals(
            "خاصہ دوم", books.parseDarja("خاصہ ثانیہ")
        )
        // Not عامہ اول via the bare اولیٰ inside it.
        assertEquals(
            "عالمیہ اول", books.parseDarja("عالمیہ اولٰی")
        )
        assertEquals(
            "عامہ دوم", books.parseDarja("aamma doam books")
        )
        assertEquals(
            "عالیہ دوم", books.parseDarja("aaliya doam")
        )
        assertEquals(
            "خاصہ دوم", books.parseDarja("khasa doam")
        )
        assertEquals(
            "عامہ اول", books.parseDarja("aamma awwal")
        )
        assertEquals(
            "تخصص فی العلوم العربیۃ",
            books.parseDarja(
                "takhassus fil uloom il arabia"
            )
        )
        // Stored synonym text decides the match.
        val saniya = BookEntry(
            title = "Kitab", yearUr = "عالمیہ ثانیہ"
        )
        assertTrue(
            books.entryDarjaMatches(saniya, "عالمیہ دوم")
        )
        assertFalse(
            books.entryDarjaMatches(saniya, "عامہ دوم")
        )
        val ula = BookEntry(
            title = "Kitab", yearUr = "عالمیہ اولٰی"
        )
        assertTrue(
            books.entryDarjaMatches(ula, "عالمیہ اول")
        )
        assertFalse(
            books.entryDarjaMatches(ula, "عامہ اول")
        )
        val roman = BookEntry(
            title = "Kitab", yearUr = "aamma doam"
        )
        assertTrue(
            books.entryDarjaMatches(roman, "عامہ دوم")
        )
        // Synonym words are darja words, not book words.
        assertTrue(
            books.parseSmartFilters("aamma doam", null)
                .bookTokens.isEmpty()
        )
        // Bare ثانیہ still needs darja context.
        assertNull(books.parseDarja("ثانیہ"))
        assertEquals(
            "عامہ دوم", books.parseDarja("درجہ ثانیہ")
        )
    }

    // NEW2: a short darja equality list unions with
    // the keyword fetch — bare تخصص shows yearUr
    // rows past its 12 darja-field rows, up to cap.
    @Test
    fun bareDarjaShortEqualityUnions() = runBlocking {
        val books = BookRepository(context, db)
        db.localDataMetaDao().upsert(
            LocalDataMetaEntity("books", 1, now, 37)
        )
        val darjaRows = (1..12).map { i ->
            LocalBookEntity.fromBookEntry(
                BookEntry(
                    id = "darja_$i",
                    title = "Takhassus Darja $i",
                    driveUrl = "https://drive.google.com" +
                        "/file/d/d$i",
                    darja = "تخصص فی الفقہ",
                    keywords = listOf("takhassus", "تخصص")
                )
            )
        }
        val yearUrRows = (1..25).map { i ->
            LocalBookEntity.fromBookEntry(
                BookEntry(
                    id = "yearur_$i",
                    title = "Takhassus YearUr $i",
                    driveUrl = "https://drive.google.com" +
                        "/file/d/y$i",
                    yearUr = "تخصص فی الفقہ",
                    keywords = listOf("takhassus", "تخصص")
                )
            )
        }
        db.localBookDao().insertAll(darjaRows + yearUrRows)
        val outcome = books.searchKeyword(
            "takhassus", isOnline = false
        )
        assertEquals(30, outcome.entries.size)
        assertTrue(
            outcome.entries.any {
                it.id.startsWith("yearur_")
            }
        )
        // Dedup by id across the union.
        assertEquals(
            outcome.entries.size,
            outcome.entries.map { it.id }.distinct().size
        )
    }

    // NEW3: Arabic comma ، combined, never
    // volume 3. Round 58 Area C (F13): ، is a
    // SAFE list separator ({3,4} whole, like
    // the semicolon — it is no decimal mark),
    // while the ASCII comma stays unsafe.
    @Test
    fun arabicCommaCombinedMirrorsAscii() {
        val books = BookRepository(context, db)
        for (raw in listOf("جلد-3،4", "جلد 3,4")) {
            assertTrue(raw, isCombinedLikeBookVolume(raw))
            assertNull(raw, boundedBookVolumeNumber(raw))
            assertEquals(raw, normalizeBookVolume(raw))
        }
        assertEquals(
            setOf(3, 4),
            combinedBookVolumeNumbers("جلد-3،4")
        )
        assertTrue(
            combinedBookVolumeNumbers("جلد 3,4")
                .isEmpty()
        )
        assertNull(
            unsafeCombinedBookVolumeKey("جلد-3،4")
        )
        // All-equal Arabic-comma form is that volume,
        // like 3,3.
        assertEquals(3, boundedBookVolumeNumber("3،3"))
        val shipped = BookEntry(
            title = "وفاء الوفا (تاریخ مدینہ) جلد-3،4"
        )
        assertTrue(
            titleHasCombinedLikeBookVolume(shipped.title)
        )
        assertNull(books.volumeNumber(shipped))
        // Round 58 Area C (F13): the shipped
        // جلد-3،4 names {3,4} whole.
        assertEquals(
            setOf(3, 4), books.volumeNumbers(shipped)
        )
        val vol4 = BookEntry(
            title = "وفاء الوفا جلد 4", volume = "4"
        )
        assertEquals(
            listOf(shipped, vol4),
            books.filterToVolume(listOf(shipped, vol4), 4)
        )
        assertEquals(
            1, books.filterToVolume(listOf(shipped), 4).size
        )
        // Query side: no single volume, no first count.
        assertNull(books.requestedVolume("وفاء جلد-3،4"))
        assertNull(books.requestedVolume("wafa jild 3،4"))
        assertNull(books.firstVolumesCount("pehli 3،4 jild"))
        // Dedup: whole phrase strips, key carries
        // the set, distinct from جلد-3 / جلد-3،5.
        val key = books.bookDedupKey(shipped)
        assertTrue(key, key.endsWith("|3/4"))
        assertEquals(
            key,
            books.bookDedupKey(
                BookEntry(
                    title = "وفاء الوفا (تاریخ مدینہ) حصہ-3،4"
                )
            )
        )
        assertFalse(
            key == books.bookDedupKey(
                BookEntry(title = "وفاء الوفا جلد-3")
            )
        )
        assertFalse(
            key == books.bookDedupKey(
                BookEntry(title = "وفاء الوفا جلد-3،5")
            )
        )
        // Shipped حصہ-1،2 twin shape.
        assertTrue(
            titleHasCombinedLikeBookVolume(
                "مصباح العربیة شرح منھاج العربية حصہ-1،2"
            )
        )
    }

    // NEW4: want-word + count digit keeps the
    // want-words as fetch tokens, not the bare digit.
    @Test
    fun wantWordCountDigitKeepsWantWords() {
        val books = BookRepository(context, db)
        assertEquals(
            listOf("مکمل", "جلدیں"),
            books.tokenize("مکمل 5 جلدیں")
        )
        assertEquals(
            listOf("تمام", "جلدیں"),
            books.tokenize("تمام 5 جلدیں")
        )
        assertEquals(
            listOf("مکمل", "سیٹ"),
            books.tokenize("مکمل سیٹ 2")
        )
        // Guards: bare digit and single-volume forms
        // keep the digit exactly as before.
        assertEquals(listOf("5"), books.tokenize("5"))
        assertEquals(listOf("5"), books.tokenize("جلد 5"))
        // A calendar year is not a set count digit.
        assertTrue(
            "2023" in books.tokenize("مکمل سیٹ 2023")
        )
        // Beside a book name the want-words still drop.
        assertEquals(
            listOf("bahar"),
            books.tokenize("bahar mukammal set")
        )
    }

    // NEW5: number word + set noun is a reversed
    // set count; the word leaves the fetch tokens.
    @Test
    fun numberWordSetCountFormsSet() {
        val books = BookRepository(context, db)
        for (query in listOf(
            "bahar teen set", "bahar three sets",
            "بہار تین سیٹ"
        )) {
            assertTrue(query, books.isSetRequest(query))
            assertEquals(query, 3, books.firstVolumesCount(query))
            assertEquals(query, 3, books.reversedSetCount(query))
        }
        assertEquals(
            listOf("bahar"), books.tokenize("bahar teen set")
        )
        assertEquals(
            listOf("بہار"), books.tokenize("بہار تین سیٹ")
        )
        assertEquals(
            "تین", books.reversedSetCountWord("بہار تین سیٹ")
        )
        // Guards: a number word with no set noun is
        // content, and bare set forms nothing.
        assertFalse(books.isSetRequest("bahar teen kitab"))
        assertTrue("teen" in books.tokenize("bahar teen"))
        assertFalse(books.isSetRequest("bahar set"))
        assertNull(books.reversedSetCount("bahar set"))
    }

    // NEW6: first storable alias wins at retract,
    // FCM parse and launch extraction.
    @Test
    fun invalidPrimaryAliasDoesNotShadowValid() {
        assertEquals(
            "valid_1",
            fcmRetractAnnouncementId(
                mapOf(
                    "announcementId" to "a/b",
                    "id" to "valid_1"
                )
            )
        )
        assertEquals(
            "valid_2",
            fcmRetractAnnouncementId(
                mapOf(
                    "announcementId" to ".",
                    "announcement_id" to "valid_2"
                )
            )
        )
        assertEquals(
            "",
            fcmRetractAnnouncementId(
                mapOf("announcementId" to "__x__")
            )
        )
        val fcm = AnnouncementParser.parseFromFcmData(
            messageId = "m1",
            notificationTitle = null,
            notificationBody = null,
            data = mapOf(
                "announcementId" to "a/b",
                "id" to "valid_1",
                "title" to "T",
                "body" to "B"
            )
        )
        assertEquals("valid_1", fcm?.id)
        // A non-storable messageId is judged apart:
        // the deterministic push_ mint, not a reject.
        val minted = AnnouncementParser.parseFromFcmData(
            messageId = "a/b",
            notificationTitle = null,
            notificationBody = null,
            data = mapOf(
                "announcementId" to "a/b",
                "title" to "T",
                "body" to "B"
            )
        )
        assertTrue(minted?.id?.startsWith("push_") == true)
        // A storable messageId still falls back.
        val byMessage = AnnouncementParser.parseFromFcmData(
            messageId = "0:123%abc",
            notificationTitle = null,
            notificationBody = null,
            data = mapOf("title" to "T", "body" to "B")
        )
        assertEquals("0:123%abc", byMessage?.id)
        val intent = Intent().apply {
            putExtra(
                AnnouncementNotificationHelper
                    .EXTRA_ANNOUNCEMENT_ID,
                "a/b"
            )
            putExtra("id", "valid_1")
        }
        assertEquals(
            "valid_1",
            AnnouncementNotificationHelper
                .extractLaunchRequestFromIntent(intent)
                ?.announcementId
        )
        val badOnly = Intent().apply {
            putExtra(
                AnnouncementNotificationHelper
                    .EXTRA_ANNOUNCEMENT_ID,
                "a/b"
            )
        }
        assertNull(
            AnnouncementNotificationHelper
                .extractLaunchRequestFromIntent(badOnly)
        )
    }

    // NEW7: stored corrupt plain pending-delete ids
    // filter on read, quarantine aside, free the cap.
    @Test
    fun storedCorruptPendingDeleteIdsQuarantined() {
        val arr = JSONArray()
        listOf("a/b", ".", "..", "__x__", "valid_1", " valid_2 ")
            .forEach { arr.put(it) }
        schedulePrefs().edit()
            .putString(
                "pending_delete_announcement_ids",
                arr.toString()
            ).commit()
        assertEquals(
            setOf("valid_1"),
            AnnouncementScheduleStore.getPendingDeletes(context)
        )
        // Cluster B reclassify (proof): Android
        // org.json JSONStringer escapes '/' as
        // "\/", so the quarantined raw carries
        // a\/b, never a/b — the quarantine
        // itself worked; the assert form was
        // wrong for the Android serializer.
        assertTrue(
            schedulePrefs().readPreservedCorruptRaw(
                "pending_delete_announcement_ids"
            )?.contains("a\\/b") == true
        )
        // The next write persists only valid ids.
        AnnouncementScheduleStore.addPendingDelete(
            context, "valid_3"
        )
        val storedRaw = schedulePrefs().getString(
            "pending_delete_announcement_ids", ""
        ).orEmpty()
        assertFalse("a\\/b" in storedRaw)
        assertEquals(
            setOf("valid_1", "valid_3"),
            AnnouncementScheduleStore.getPendingDeletes(context)
        )
        // An invalid id holds no cap slot: 100 valid
        // plus a corrupt newest still read all 100.
        val full = JSONArray()
        for (i in 0 until 100) full.put("p$i")
        full.put("a/b")
        schedulePrefs().edit()
            .putString(
                "pending_delete_announcement_ids",
                full.toString()
            ).commit()
        val pending =
            AnnouncementScheduleStore.getPendingDeletes(context)
        assertEquals(100, pending.size)
        assertTrue("p0" in pending)
        // Structured entries are untouched by the
        // plain-id filter (tombstone/retry shapes).
        val prefs = context.getSharedPreferences(
            "one_crore_announcement_history_prefs",
            Context.MODE_PRIVATE
        )
        prefs.edit().putString(
            "ordered_test",
            JSONArray().put("a/b:123").put("retry2_x_1")
                .toString()
        ).commit()
        assertEquals(
            listOf("a/b:123", "retry2_x_1"),
            OrderedIdListStore.read(prefs, "ordered_test", 10)
        )
    }

    // NEW8: zero-valid garbage v2/v1 preserved aside
    // on every branch before persist destroys it.
    @Test
    fun askHistoryGarbagePreservedEveryBranch() {
        val prefs = context.getSharedPreferences(
            "ask_history_prefs", Context.MODE_PRIVATE
        )
        // Garbage v2, no v1.
        prefs.edit().clear()
            .putString("history_v2", "garbage v2 only")
            .commit()
        assertTrue(AskHistoryStore.load(context).isEmpty())
        assertTrue(
            prefs.readPreservedCorruptRaw("history_v2")
                ?.contains("garbage v2 only") == true
        )
        AskHistoryStore.save(context, AskMode.BOOK, "bahar")
        assertTrue(
            prefs.readPreservedCorruptRaw("history_v2")
                ?.contains("garbage v2 only") == true
        )
        assertEquals(1, AskHistoryStore.load(context).size)
        // Garbage v1 alone.
        prefs.edit().clear()
            .putString("history_v1", "garbage v1 only")
            .commit()
        assertTrue(AskHistoryStore.load(context).isEmpty())
        assertTrue(
            prefs.readPreservedCorruptRaw("history_v1")
                ?.contains("garbage v1 only") == true
        )
        AskHistoryStore.save(context, AskMode.BOOK, "bahar")
        assertFalse("history_v1" in prefs.all.keys)
        assertTrue(
            prefs.readPreservedCorruptRaw("history_v1")
                ?.contains("garbage v1 only") == true
        )
        // Valid v2 beside garbage v1: persist guard.
        prefs.edit().clear()
            .putString("history_v2", "Q\u0001wazu tareeqa")
            .putString("history_v1", "garbage beside valid")
            .commit()
        assertEquals(1, AskHistoryStore.load(context).size)
        AskHistoryStore.save(context, AskMode.BOOK, "bahar")
        assertTrue(
            prefs.readPreservedCorruptRaw("history_v1")
                ?.contains("garbage beside valid") == true
        )
    }

    // NEW9: non-ASCII IRI path/query/fragment
    // validates and opens percent-encoded; the host
    // stays strict ASCII.
    @Test
    fun nonAsciiIriValidatesAndOpensEncoded() {
        val iri = "https://ur.wikipedia.org/wiki/پاکستان"
        val encoded = "https://ur.wikipedia.org/wiki/" +
            "%D9%BE%D8%A7%DA%A9%D8%B3%D8%AA%D8%A7%D9%86"
        assertTrue(isValidHttpUrlWithHost(iri))
        assertTrue(isAllowedAskLink(iri))
        assertEquals(encoded, httpsUrlForOpening(iri))
        assertEquals(
            encoded, percentEncodeNonAsciiUrlSuffix(iri)
        )
        assertEquals(
            "https://example.com/search?q=" +
                "%D8%A7%D8%B1%D8%AF%D9%88#%D9%BE",
            httpsUrlForOpening(
                "https://example.com/search?q=اردو#پ"
            )
        )
        // Existing escapes pass through untouched.
        assertEquals(
            encoded, httpsUrlForOpening(encoded)
        )
        // Non-ASCII host / userinfo still fail.
        assertFalse(
            isValidHttpUrlWithHost("https://مثال.com/پاکستان")
        )
        assertFalse(isAllowedAskLink("https://مثال.com/x"))
        assertNull(
            percentEncodeNonAsciiUrlSuffix(
                "https://مثال.com/x"
            )
        )
        assertFalse(
            isValidHttpUrlWithHost(
                "https://user@example.com/پاکستان"
            )
        )
        // Linkify keeps the IRI text, opens encoded.
        val linkified = buildLinkifiedAnnouncementBody(
            "dekho $iri end"
        )
        val annotations = linkified.getLinkAnnotations(
            0, linkified.length
        )
        assertEquals(1, annotations.size)
        assertEquals(
            encoded,
            (annotations.first().item as LinkAnnotation.Url).url
        )
        assertTrue(iri in linkified.text)
    }

    // NEW10: ordinal pair is a combined set;
    // parenthesised ordinal dedups with its digits.
    @Test
    fun ordinalPairCombinedAndParenOrdinalDedup() {
        val books = BookRepository(context, db)
        val shipped = BookEntry(
            title = "خلاصۃالنحو - حصہ اول و دوم "
        )
        assertEquals(
            setOf(1, 2),
            ordinalPairBookVolumeNumbers(shipped.title)
        )
        assertEquals(setOf(1, 2), books.volumeNumbers(shipped))
        assertNull(books.volumeNumber(shipped))
        assertEquals(
            listOf(shipped),
            books.filterToVolume(listOf(shipped), 2)
        )
        assertNull(
            books.requestedVolume("خلاصہ حصہ اول و دوم")
        )
        assertNull(
            books.firstVolumesCount("حصہ اول و دوم")
        )
        // Field form.
        assertNull(boundedBookVolumeNumber("حصہ اول و دوم"))
        assertEquals(
            "حصہ اول و دوم", normalizeBookVolume("حصہ اول و دوم")
        )
        assertEquals(
            setOf(1, 2),
            books.volumeNumbers(
                BookEntry(
                    title = "کتاب", volume = "حصہ اول و دوم"
                )
            )
        )
        // Dedup meets the digit combined twin.
        assertEquals(
            books.bookDedupKey(
                BookEntry(title = "کتاب جلد 1/2")
            ),
            books.bookDedupKey(
                BookEntry(title = "کتاب حصہ اول و دوم")
            )
        )
        // All-equal pair is the single volume.
        assertEquals(
            setOf(1),
            books.volumeNumbers(
                BookEntry(title = "کتاب حصہ اول و اول")
            )
        )
        // Parenthesised ordinal: volume + dedup twin.
        val paren = BookEntry(
            title = "مقدمہ تفسیر میزان الادیان جلد (اول)"
        )
        assertEquals(1, books.volumeNumber(paren))
        assertEquals(
            books.bookDedupKey(
                BookEntry(
                    title = "مقدمہ تفسیر میزان الادیان جلد 1"
                )
            ),
            books.bookDedupKey(paren)
        )
    }
}
