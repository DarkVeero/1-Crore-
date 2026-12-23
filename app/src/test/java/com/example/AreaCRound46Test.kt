package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementFrequencyStore
import com.example.announcements.AnnouncementHistoryStore
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementScheduleStore
import com.example.announcements.OrderedIdListStore
import com.example.announcements.isValidHttpUrlWithHost
import com.example.data.local.AppDatabase
import com.example.data.local.ordinalPairBookVolumeNumbers
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.LocalDataSync
import com.example.qa.canonicalConfigLanguage
import java.time.Instant
import java.util.Locale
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

// Round 46 Area C regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound46Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()
    private val day = 24L * 60L * 60L * 1000L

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
            "one_crore_milestone_announcements_prefs"
        ).forEach { name ->
            context.getSharedPreferences(
                name, Context.MODE_PRIVATE
            ).edit().clear().commit()
        }
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun books() = BookRepository(context, db)

    private fun announcementJson(
        id: String,
        title: String = "T",
        start: Long = now - day,
        updated: Long = now - day
    ): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("body", "B")
        .put("startAtMillis", start)
        .put("endAtMillis", now + day)
        .put("updatedAtMillis", updated)
        .put("cloudPublished", true)

    private fun historyEntry(
        id: String,
        recordedAt: Long,
        title: String = "T"
    ): JSONObject = JSONObject()
        .put("announcement", announcementJson(id, title))
        .put("recordedAtMillis", recordedAt)
        .put("status", "shown")

    // P2: structural recency is last-occurrence
    // per parent object, non-scalar stamp is 0 —
    // org.json semantics, not max/array-max.
    @Test
    fun structuralLastOccurrenceScalar() {
        val stale = now - 30 * day
        fun slot(rawEntry: String) =
            "[{\"announcement\":{\"id\":\"x\"," +
                "\"title\":\"T\"},$rawEntry}]"
        // Duplicate: fake future first, stale last.
        assertEquals(
            stale,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    slot(
                        "\"recordedAtMillis\":$now," +
                            "\"recordedAtMillis\":$stale"
                    ),
                    now
                )
        )
        // Duplicate the other way: last wins too.
        assertEquals(
            now,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    slot(
                        "\"recordedAtMillis\":$stale," +
                            "\"recordedAtMillis\":$now"
                    ),
                    now
                )
        )
        // Array / object stamp ranks 0, never fresh.
        assertEquals(
            0L,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    slot("\"recordedAtMillis\":[$now]"),
                    now
                )
        )
        assertEquals(
            0L,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(
                    slot(
                        "\"recordedAtMillis\":" +
                            "{\"t\":$now}"
                    ),
                    now
                )
        )
        // Max across parent objects still holds:
        // newest entry in the slot ranks it.
        val twoEntries = JSONArray()
            .put(historyEntry("a", stale))
            .put(historyEntry("b", now - day))
            .toString()
        assertEquals(
            now - day,
            AnnouncementHistoryStore
                .cheapHistorySlotRecency(twoEntries, now)
        )
        // Frequency shape: timestamps is a real
        // array field (last array wins), a scalar
        // field wrapped in an array is 0.
        val stamps = OrderedIdListStore
            .boundedJsonFieldStampMax(
                "{\"timestamps\":[$now]," +
                    "\"timestamps\":[$stale]," +
                    "\"lastShownAtMillis\":[$now]}",
                setOf("timestamps", "lastShownAtMillis"),
                fieldDepth = 1,
                maxScanChars = 10_000,
                arrayStampFields = setOf("timestamps")
            )
        assertEquals(stale, stamps["timestamps"])
        assertEquals(0L, stamps["lastShownAtMillis"])
    }

    // P2: allKnown fair allowance — 4_100 small
    // stale slots cannot exhaust the scan budget
    // before a larger recent slot; unknown slots
    // interleave with tombstones, never behind
    // the whole tombstone cap.
    @Test
    fun allKnownFairAllowanceProtectsRecent() {
        val allowances = AnnouncementHistoryStore
            .fairScanAllowances(
                List(4_100) { 3_900 } + listOf(200_000),
                budget = 16_000_000
            )
        assertTrue(allowances.sum() <= 16_000_000)
        assertTrue(allowances.last() > 0)
        assertEquals(
            listOf(
                "recent", "partial", "unknown1",
                "tomb1", "unknown2", "tomb2", "stale"
            ),
            AnnouncementHistoryStore.allKnownSlotOrder(
                listOf("recent" to 200L),
                listOf("partial" to 100L),
                listOf("unknown1", "unknown2"),
                listOf("tomb1", "tomb2"),
                listOf("stale")
            )
        )

        val prefs = context.getSharedPreferences(
            "one_crore_announcement_history_prefs",
            Context.MODE_PRIVATE
        )
        // One stale slot raw of exactly ~3_900
        // chars, repeated: 4_100 of them are the
        // budget-exhausting crowd.
        val base = JSONArray()
            .put(historyEntry("stale_id", now - 30 * day))
            .toString()
        val staleRaw = JSONArray()
            .put(
                historyEntry(
                    "stale_id", now - 30 * day,
                    title = "x".repeat(
                        3_900 - base.length + 1
                    )
                )
            )
            .toString()
        val editor = prefs.edit()
        repeat(4_100) { i ->
            editor.putString(
                "history_items_a%04d".format(i),
                staleRaw
            )
        }
        // Larger recent slot: recent entry first,
        // mega stale tail behind it.
        editor.putString(
            "history_items_zzz_recent",
            JSONArray()
                .put(historyEntry("recent_known", now))
                .put(
                    historyEntry(
                        "old_tail", now - 30 * day,
                        title = "y".repeat(200_000)
                    )
                )
                .toString()
        )
        repeat(30) { slot ->
            val arr = JSONArray()
            repeat(200) { i ->
                arr.put("tomb_${slot}_$i")
            }
            editor.putString(
                "history_tombstones_t%02d".format(slot),
                arr.toString()
            )
        }
        editor.commit()
        val ids = AnnouncementHistoryStore
            .allKnownAnnouncementIds(context)
        assertTrue("recent_known" in ids)
        assertTrue(ids.size <= 5_000)
        assertTrue(ids.any { it.startsWith("tomb_") })
    }

    // P2: one shared alias + precedence table —
    // candidate rank == parser read, alias-only
    // stored copies parse their stamps.
    @Test
    fun candidateParserAliasPrecedence() {
        val isoMillis = (now / day) * day
        val iso = Instant.ofEpochMilli(isoMillis)
            .toString()
        for (key in listOf(
            "start_at", "startsAt", "beginAt"
        )) {
            val obj = announcementJson("alias_start")
                .put(key, iso)
            obj.remove("startAtMillis")
            assertEquals(
                key, isoMillis,
                OrderedIdListStore
                    .candidateEffectiveStartMillis(obj)
            )
            assertEquals(
                key, isoMillis,
                AnnouncementItem.fromJsonObject(obj)
                    ?.effectiveStartAtMillis
            )
        }
        for (key in listOf("updated_at", "modifiedAt")) {
            val obj = announcementJson("alias_upd")
                .put(key, iso)
            obj.remove("updatedAtMillis")
            assertEquals(
                key, isoMillis,
                OrderedIdListStore
                    .candidateUpdatedMillis(obj)
            )
            assertEquals(
                key, isoMillis,
                AnnouncementItem.fromJsonObject(obj)
                    ?.updatedAtMillis
            )
        }
        // Precedence, not max: updatedAt (first
        // alias) old beside updatedAtMillis future
        // ranks and parses OLD.
        val precedence = announcementJson(
            "prec", updated = now + day
        ).put("updatedAt", now - 2 * day)
        assertEquals(
            now - 2 * day,
            OrderedIdListStore
                .candidateUpdatedMillis(precedence)
        )
        assertEquals(
            now - 2 * day,
            AnnouncementItem.fromJsonObject(precedence)
                ?.updatedAtMillis
        )
        // Invalid first alias falls to the next.
        val invalidFirst = announcementJson(
            "prec2", updated = now - day
        ).put("updatedAt", "not-a-date")
        assertEquals(
            now - day,
            OrderedIdListStore
                .candidateUpdatedMillis(invalidFirst)
        )
        // The stale copy no longer wins the scan:
        // copy A ranks by its parsed (old)
        // updatedAt, copy B is genuinely newer.
        val arr = JSONArray()
            .put(
                announcementJson(
                    "dup", title = "Stale A",
                    updated = now
                ).put("updatedAt", now - 2 * day)
            )
            .put(
                announcementJson(
                    "dup", title = "Newer B",
                    updated = now - day
                )
            )
        context.getSharedPreferences(
            "one_crore_scheduled_announcements_prefs",
            Context.MODE_PRIVATE
        ).edit()
            .putString(
                "scheduled_announcement_items",
                arr.toString()
            )
            .commit()
        assertEquals(
            "Newer B",
            AnnouncementScheduleStore
                .getAllAnnouncements(context)
                .first { it.id == "dup" }.title
        )
    }

    // P2: vocalised type import canonicalises;
    // plural past papers is past_paper.
    @Test
    fun vocalisedTypeImport() {
        assertEquals(
            "sharh",
            LocalDataSync.canonicalImportType("شَرْح")
        )
        assertEquals(
            "guide",
            LocalDataSync.canonicalImportType("حَلّ")
        )
        assertEquals(
            "past_paper",
            LocalDataSync.canonicalImportType(
                "past papers"
            )
        )
        assertEquals(
            "past_paper",
            LocalDataSync.canonicalImportType(
                "past_papers"
            )
        )
    }

    // P3: full format-control class folds in
    // segment judges; حلی is not guide.
    @Test
    fun invisibleFormatControlsAndHali() {
        assertNull(
            books().requestedType("م\u200Bحل")
        )
        assertNull(
            books().parseAudience("م\u200Bطالبہ")
        )
        assertNull(
            books().parseAudience("طالب\u200Bان")
        )
        assertNull(
            books().parseAudience("م\u206Aطالبہ")
        )
        assertNull(books().requestedType("حلی"))
        assertEquals(
            "guide", books().requestedType("حل")
        )
        assertEquals(
            "girls", books().parseAudience("طالبہ")
        )
    }

    // P3: audience both-forms canonicalise on
    // import and filter; Locale.ROOT everywhere
    // (Turkish GIRLS / ENGLISH / ARABIC).
    @Test
    fun audienceBothFormsAndLocale() {
        for ((raw, expected) in listOf(
            "all" to "students",
            "everyone" to "students",
            "both" to "students",
            "students" to "students",
            "general" to "general",
            "students/girls" to "students",
            "general/girls" to "students",
            "all/boys" to "students",
            "everyone/girls" to "students",
            "girls" to "girls",
            "boys" to "boys"
        )) {
            assertEquals(
                raw, expected,
                LocalDataSync
                    .canonicalImportAudience(raw)
            )
        }
        val bothBook = BookEntry(
            id = "b1", title = "کتاب", type = "book",
            audience = "general/girls"
        )
        for (aud in listOf("boys", "girls")) {
            assertTrue(
                books().matchesFilters(
                    bothBook,
                    BookRepository.SmartFilters(
                        audience = aud
                    )
                )
            )
        }
        val allBook = BookEntry(
            id = "b2", title = "کتاب", type = "book",
            audience = "all"
        )
        assertTrue(
            books().matchesFilters(
                allBook,
                BookRepository.SmartFilters(
                    audience = "boys"
                )
            )
        )
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr"))
            assertEquals(
                "girls", books().parseAudience("GIRLS")
            )
            assertEquals(
                "en",
                LocalDataSync.canonicalImportLanguage(
                    "ENGLISH"
                )
            )
            assertEquals(
                "en", canonicalConfigLanguage("ENGLISH")
            )
            assertEquals(
                "ar", canonicalConfigLanguage("ARABIC")
            )
        } finally {
            Locale.setDefault(previous)
        }
    }

    // P3: ordinal strip punctuation/parens;
    // hyphen ordinal is a range like "to".
    @Test
    fun ordinalStripAndHyphenRange() {
        assertEquals(
            setOf(1, 2, 3),
            ordinalPairBookVolumeNumbers(
                "part first-third"
            )
        )
        assertEquals(
            setOf(1, 2, 3),
            ordinalPairBookVolumeNumbers(
                "part first to third"
            )
        )
        assertEquals(
            setOf(1, 3),
            ordinalPairBookVolumeNumbers(
                "part first/third"
            )
        )
        assertEquals(
            setOf(1, 2, 3),
            ordinalPairBookVolumeNumbers("حصہ اول-سوم")
        )
        val plain = books().bookDedupKey(
            BookEntry(title = "Bahar part first and second")
        )
        for (title in listOf(
            "Bahar part first. second",
            "Bahar part (first and second)",
            "Bahar (first and second) part"
        )) {
            assertEquals(
                title, plain,
                books().bookDedupKey(
                    BookEntry(title = title)
                )
            )
        }
        assertEquals(
            books().bookDedupKey(
                BookEntry(title = "Bahar حصہ اول و دوم")
            ),
            books().bookDedupKey(
                BookEntry(title = "Bahar حصہ اول۔ دوم")
            )
        )
    }

    // P3: hawala label grammar — جات, paren,
    // Urdu full stop, dash, U+200B, >32 marks,
    // duplicate label strip; possessive content
    // keeps whole.
    @Test
    fun hawalaLabelGrammar() {
        val maxHawala = "x".repeat(4_096)
        for (raw in listOf(
            "حوالہ جات: $maxHawala",
            "(حوالہ: $maxHawala)",
            "حوالہ۔ $maxHawala",
            "حوالہ - $maxHawala",
            "حوالہ: حوالہ: $maxHawala",
            "حو\u200Bالہ: $maxHawala",
            "ح" + "\u064E".repeat(40) +
                "والہ: $maxHawala"
        )) {
            assertEquals(
                raw.take(24), maxHawala,
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
        assertEquals(
            "حوالہ کی کتاب",
            LocalDataSync.boundedHawalaReference(
                "حوالہ کی کتاب"
            )
        )
        assertEquals(
            "حوالہ جات کی کتاب",
            LocalDataSync.boundedHawalaReference(
                "حوالہ جات کی کتاب"
            )
        )
        assertEquals(
            "حوالہجات کی کتاب",
            LocalDataSync.boundedHawalaReference(
                "حوالہجات کی کتاب"
            )
        )
        assertEquals(
            "کتاب، ص 5",
            LocalDataSync.boundedHawalaReference(
                "حوالہ: کتاب، ص 5"
            )
        )
    }

    // P3: frequency mega past the scan bound is
    // unknown tier (fresh stamp past 1M survives
    // stale eviction); duplicate/array fake
    // fresh inside the scan evicts as stale.
    @Test
    fun frequencyMegaUnknownTier() {
        val prefs = context.getSharedPreferences(
            "one_crore_announcements_prefs",
            Context.MODE_PRIVATE
        )
        var editor = prefs.edit()
        repeat(250) { i ->
            editor.putString(
                AnnouncementFrequencyStore.stateKey(
                    "u1", "s%04d".format(i)
                ),
                JSONObject()
                    .put(
                        "lastShownAtMillis",
                        now - 30 * day
                    )
                    .toString()
            )
        }
        val megaKey = AnnouncementFrequencyStore
            .stateKey("u1", "mega_past_scan")
        editor.putString(
            megaKey,
            "{\"pad\":\"" + "x".repeat(1_000_100) +
                "\",\"lastShownAtMillis\":$now}"
        ).commit()
        AnnouncementFrequencyStore
            .pruneFrequencyRecords(context, "u1")
        assertTrue(prefs.contains(megaKey))

        for (fake in listOf(
            "{\"lastShownAtMillis\":$now," +
                "\"lastShownAtMillis\":${now - 30 * day}," +
                "\"pad\":\"" + "y".repeat(9_000) + "\"}",
            "{\"lastShownAtMillis\":[$now]," +
                "\"pad\":\"" + "y".repeat(9_000) + "\"}"
        )) {
            prefs.edit().clear().commit()
            editor = prefs.edit()
            repeat(250) { i ->
                editor.putString(
                    AnnouncementFrequencyStore.stateKey(
                        "u1", "f%04d".format(i)
                    ),
                    JSONObject()
                        .put("lastShownAtMillis", now)
                        .toString()
                )
            }
            val fakeKey = AnnouncementFrequencyStore
                .stateKey("u1", "mega_fake_fresh")
            editor.putString(fakeKey, fake).commit()
            AnnouncementFrequencyStore
                .pruneFrequencyRecords(context, "u1")
            assertFalse(prefs.contains(fakeKey))
        }
    }

    // P3: exact IANA IPv4 prefixes; generic
    // IPv6 tail judged by address, not spelling;
    // translation prefixes still judge embedded.
    @Test
    fun ipv4ExactPrefixesAndGenericTail() {
        for (good in listOf(
            "https://192.0.1.1/x",
            "https://192.88.1.1/x",
            "https://198.51.1.1/x",
            "https://203.0.1.1/x",
            "https://[2606:4700:4700::192.168.0.1]/x",
            "https://[2606:4700:4700::c0a8:1]/x",
            "https://[64:ff9b::808:808]/x"
        )) {
            assertTrue(good, isValidHttpUrlWithHost(good))
        }
        for (bad in listOf(
            "https://192.0.0.1/x",
            "https://192.0.2.1/x",
            "https://192.88.99.1/x",
            "https://198.51.100.1/x",
            "https://203.0.113.1/x",
            "https://[::ffff:192.168.0.1]/x",
            "https://[64:ff9b::c0a8:1]/x",
            "https://[2002:c0a8:1::1]/x"
        )) {
            assertFalse(bad, isValidHttpUrlWithHost(bad))
        }
    }

    // Starter v14 still imports whole:
    // qa 2,220 / notes 1,553 / books 4,260
    // (durood file: 136, verified statically —
    // it is not a bundled asset).
    @Test
    fun starterV14StillImports() {
        val text = context.assets
            .open("local-data/starter-v14.json")
            .bufferedReader().use { it.readText() }
        val root = JSONObject(text)
        assertEquals(14, root.optInt("version"))
        assertEquals(
            2_220,
            LocalDataSync.parseQaArray(
                root.optJSONArray("qa")
            ).size
        )
        assertEquals(
            1_553,
            LocalDataSync.parseBookArray(
                root.optJSONArray("notes")
            ).size
        )
        assertEquals(
            4_276,
            LocalDataSync.parseBookArray(
                root.optJSONArray("books")
            ).size
        )
    }
}
