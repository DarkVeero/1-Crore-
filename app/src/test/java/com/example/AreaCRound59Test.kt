package com.example

import android.content.Context
import androidx.compose.ui.text.LinkAnnotation
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.announcements.AnnouncementItem
import com.example.announcements.AnnouncementParser
import com.example.announcements.OrderedIdListStore
import com.example.announcements.fcmRetractKind
import com.example.announcements.fcmSyncRequested
import com.example.announcements.isValidHttpUrlWithHost
import com.example.data.local.AppDatabase
import com.example.data.local.LocalBookEntity
import com.example.data.local.boundedBookVolumeNumber
import com.example.data.local.buildAudienceDarjaQuery
import com.example.data.local.combinedBookVolumeNumbers
import com.example.data.local.normalizeBookVolume
import com.example.data.local.ordinalPairBookVolumeNumbers
import com.example.data.local.titleCombinedBookVolumeNumbers
import com.example.qa.BookEntry
import com.example.qa.BookRepository
import com.example.qa.GeminiBookSuggest
import com.example.qa.LocalDataSync
import com.example.qa.canonicalBookType
import com.example.qa.canonicalConfigLanguage
import com.example.qa.isBookRequest
import com.example.qa.parseQaConfigData
import com.example.ui.components.buildLinkifiedAnnouncementBody
import kotlinx.coroutines.runBlocking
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

// Round 59 Area C regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound59Test {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val now = System.currentTimeMillis()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(
            context, AppDatabase::class.java
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun books() = BookRepository(context, db)

    private fun linkUrls(body: String): List<String> {
        val linkified = buildLinkifiedAnnouncementBody(body)
        return linkified.getLinkAnnotations(0, linkified.length)
            .map { (it.item as LinkAnnotation.Url).url }
    }

    // F1: a malformed PARENT ranks the array
    // stamp 0 — extra closer, missing comma,
    // duplicate with a malformed first value.
    // Legit duplicates still last-win; a
    // malformed sibling poisons only itself.
    @Test
    fun arrayStampParentMalformed() {
        fun arrayStamp(
            raw: String,
            fieldDepth: Int = 1,
            maxScanChars: Int = raw.length
        ): Long? =
            OrderedIdListStore
                .boundedJsonFieldStampMax(
                    raw, setOf("timestamps"),
                    fieldDepth = fieldDepth,
                    maxScanChars = maxScanChars,
                    arrayStampFields =
                        setOf("timestamps")
                )["timestamps"]
        for (raw in listOf(
            "{\"timestamps\":[$now]]}",
            "{\"timestamps\":[$now] \"x\":1}",
            "{\"x\":1 \"timestamps\":[$now]}",
            "{\"timestamps\":[1:2]," +
                "\"timestamps\":[$now]}",
            "{\"timestamps\":[$now]," +
                "\"timestamps\":[1:2]," +
                "\"timestamps\":[$now]}",
            "{\"timestamps\":[$now] " +
                "\"timestamps\":[0]}",
            "{\"timestamps\":[0] " +
                "\"timestamps\":[$now]}",
            "{\"timestamps\":[$now]," +
                "\"x\":[1:2]}",
            "{\"timestamps\":[$now]}}",
            "{\"timestamps\":[$now]"
        )) {
            assertEquals(raw, 0L, arrayStamp(raw))
        }
        for (raw in listOf(
            "{\"timestamps\":[$now]}",
            "{\"timestamps\":[0]," +
                "\"timestamps\":[$now]}",
            "{\"timestamps\":123," +
                "\"timestamps\":[$now]}",
            "{\"x\":[1,2]," +
                "\"timestamps\":[$now],}",
            "{\"x\":{\"a\":1}," +
                "\"timestamps\":[$now];}",
            "{/*c*/\"timestamps\":[$now]}",
            "{\"title\":\" ]} \"," +
                "\"timestamps\":[$now]}"
        )) {
            assertEquals(raw, now, arrayStamp(raw))
        }
        // A malformed sibling parent poisons
        // only itself.
        assertEquals(
            now,
            arrayStamp(
                "[{\"timestamps\":[$now]}," +
                    "{\"timestamps\":[0] \"x\":1}]",
                fieldDepth = 2
            )
        )
        // A truncated scan never poisons on
        // the unclosed tail.
        val mega = "{\"timestamps\":[$now]," +
            "\"x\":\"" + "a".repeat(500) + "\"}"
        assertEquals(
            now,
            arrayStamp(
                mega,
                maxScanChars =
                    mega.indexOf(']') + 1
            )
        )
    }

    // F2: shared hawala brackets absent from
    // linkify/validator, the older pairs the
    // validator accepted, and the next pairs
    // — all parity (linkify stop, validator
    // reject, hawala wrap, ordinal dedup).
    @Test
    fun bracketLinkifyValidatorParity() {
        for (mark in listOf(
            "\u27EC", "\u27ED", "\u207D", "\u207E",
            "\u208D", "\u208E",
            "\uFF08", "\uFF09", "\u3010", "\u3011",
            "\u00AB", "\u00BB", "\u3008", "\u3009",
            "\u2039", "\u203A", "\uFE59", "\uFE5A",
            "\u2329", "\u232A", "\u27EE", "\u27EF",
            "\u29DA", "\u29DB",
            "\u2E55", "\u2E56", "\u2E57", "\u2E58",
            "\u2E59", "\u2E5A", "\u2E5B", "\u2E5C",
            "\uFE35", "\uFE36", "\uFE37", "\uFE38",
            "\uFE39", "\uFE3A", "\uFE3B", "\uFE3C",
            "\uFE3D", "\uFE3E", "\uFE3F", "\uFE40",
            "\uFE41", "\uFE42", "\uFE43", "\uFE44",
            "\uFE45", "\uFE46", "\uFE47", "\uFE48"
        )) {
            assertEquals(
                mark,
                listOf("https://example.com/a"),
                linkUrls(
                    "see https://example.com/a${mark}b end"
                )
            )
            assertFalse(
                mark,
                isValidHttpUrlWithHost(
                    "https://example.com/a${mark}b"
                )
            )
        }
        val pairs = listOf(
            "\u2329" to "\u232A",
            "\u27EE" to "\u27EF",
            "\u29DA" to "\u29DB",
            "\u2E55" to "\u2E56",
            "\u2E57" to "\u2E58",
            "\u2E59" to "\u2E5A",
            "\u2E5B" to "\u2E5C",
            "\uFE35" to "\uFE36",
            "\uFE37" to "\uFE38",
            "\uFE39" to "\uFE3A",
            "\uFE3B" to "\uFE3C",
            "\uFE3D" to "\uFE3E",
            "\uFE3F" to "\uFE40",
            "\uFE41" to "\uFE42",
            "\uFE43" to "\uFE44",
            "\uFE45" to "\uFE46",
            "\uFE47" to "\uFE48"
        )
        val plainList = books().bookDedupKey(
            BookEntry(
                title = "Bahar part first and second"
            )
        )
        for ((open, close) in pairs) {
            assertEquals(
                open, "کتاب",
                LocalDataSync.boundedHawalaReference(
                    "${open}حوالہ: کتاب$close"
                )
            )
            assertEquals(
                open, plainList,
                books().bookDedupKey(
                    BookEntry(
                        title = "Bahar part " +
                            "${open}first and second$close"
                    )
                )
            )
        }
        // ASCII parens stay a real path char.
        assertTrue(
            isValidHttpUrlWithHost(
                "https://example.com/a_(b)"
            )
        )
        assertEquals(
            listOf("https://example.com/a"),
            linkUrls("(see https://example.com/a)")
        )
    }

    // F3: FCM delete/pause verbs, sync forms,
    // flag values, form keys, quote
    // separators. deactivate untouched.
    @Test
    fun fcmForms() {
        for (sep in listOf("\"", "'", "`")) {
            assertEquals(
                sep, "deleted",
                fcmRetractKind(
                    mapOf(
                        "type" to
                            "announcement${sep}deleted"
                    )
                )
            )
        }
        for (key in listOf(
            "event_type", "message_type",
            "action_type", "intent"
        )) {
            assertEquals(
                key, "deleted",
                fcmRetractKind(
                    mapOf(key to "deleted")
                )
            )
            assertEquals(
                key, "paused",
                fcmRetractKind(
                    mapOf(key to "paused")
                )
            )
            assertTrue(
                key,
                fcmSyncRequested(
                    mapOf(key to "sync_now")
                )
            )
        }
        for ((base, past) in listOf(
            "trash" to "trashed",
            "discard" to "discarded",
            "drop" to "dropped",
            "kill" to "killed",
            "terminate" to "terminated",
            "clear" to "cleared",
            "wipe" to "wiped",
            "scrub" to "scrubbed",
            "flush" to "flushed"
        )) {
            for (type in listOf(
                base, past,
                "announcement_$past",
                "announcement_$base",
                "${base}_announcement"
            )) {
                assertEquals(
                    type, "deleted",
                    fcmRetractKind(
                        mapOf("type" to type)
                    )
                )
            }
        }
        for ((base, past) in listOf(
            "postpone" to "postponed",
            "defer" to "deferred",
            "delay" to "delayed"
        )) {
            for (type in listOf(
                base, past,
                "announcement_$past",
                "announcement_$base",
                "${base}_announcement"
            )) {
                assertEquals(
                    type, "paused",
                    fcmRetractKind(
                        mapOf("type" to type)
                    )
                )
            }
        }
        for (type in listOf(
            "standby", "announcement_standby",
            "standby_announcement"
        )) {
            assertEquals(
                type, "paused",
                fcmRetractKind(mapOf("type" to type))
            )
        }
        assertNull(
            fcmRetractKind(
                mapOf("type" to "deactivate")
            )
        )
        assertNull(
            fcmRetractKind(
                mapOf("type" to "announcement")
            )
        )
        for (type in listOf(
            "fetch_all", "refresh_all",
            "update_all", "check_updates",
            "reload_data", "force_update",
            "hard_sync"
        )) {
            assertTrue(
                type,
                fcmSyncRequested(mapOf("type" to type))
            )
            assertTrue(
                type,
                fcmSyncRequested(mapOf(type to "true"))
            )
        }
        for (value in listOf(
            "asap", "immediate", "run_now"
        )) {
            assertTrue(
                value,
                fcmSyncRequested(
                    mapOf("sync" to value)
                )
            )
        }
        assertFalse(
            fcmSyncRequested(mapOf("sync" to "maybe"))
        )
    }

    // F4: cap aliases and weekly twins,
    // once forms, urgent/showOnce y/t,
    // targeting snake/threshold; stored-copy
    // and merge-delete parity.
    @Test
    fun capsAliases() {
        fun parse(extra: Map<String, Any?>) =
            AnnouncementParser
                .parseAnnouncementDocument(
                    id = "a1",
                    data = mapOf(
                        "title" to "T", "body" to "B"
                    ) + extra,
                    allowInactiveOrExpired = true
                )
        for (key in listOf(
            "dailyMax", "maxDaily",
            "perDayLimit", "limitPerDay",
            "dayLimit", "showsDaily",
            "daily_max", "max_daily",
            "per_day_limit", "limit_per_day",
            "day_limit", "shows_daily",
            "daily-max", "max-daily",
            "per-day-limit", "limit-per-day",
            "day-limit", "shows-daily"
        )) {
            assertEquals(
                key, 2,
                parse(mapOf(key to 2))?.maxShowsPerDay
            )
        }
        for (key in listOf(
            "weeklyMax", "maxWeekly",
            "perWeekLimit", "limitPerWeek",
            "weekLimit", "showsWeekly",
            "weekly_max", "max_weekly",
            "per_week_limit", "limit_per_week",
            "week_limit", "shows_weekly",
            "weekly-max", "max-weekly",
            "per-week-limit", "limit-per-week",
            "week-limit", "shows-weekly"
        )) {
            assertEquals(
                key, 9,
                parse(mapOf(key to 9))?.maxShowsPerWeek
            )
        }
        for (key in listOf(
            "once_only", "once-only",
            "singleShow", "single_show",
            "single-show", "oneTimeShow",
            "one_time_show", "one-time-show"
        )) {
            assertTrue(
                key,
                parse(mapOf(key to true))?.showOnce ==
                    true
            )
        }
        for (value in listOf("y", "t")) {
            assertTrue(
                value,
                parse(
                    mapOf("urgent" to value)
                )?.isUrgent == true
            )
            assertTrue(
                value,
                parse(
                    mapOf("showOnce" to value)
                )?.showOnce == true
            )
        }
        for (value in listOf("n", "f", "maybe")) {
            assertFalse(
                value,
                parse(
                    mapOf("urgent" to value)
                )?.isUrgent == true
            )
            assertFalse(
                value,
                parse(
                    mapOf("showOnce" to value)
                )?.showOnce == true
            )
        }
        for (extra in listOf(
            mapOf(
                "targeting" to
                    mapOf("inactive_days" to 7)
            ),
            mapOf(
                "targeting" to mapOf(
                    "inactive_days_threshold" to 7
                )
            ),
            mapOf(
                "targeting" to
                    mapOf("threshold" to 7)
            ),
            mapOf(
                "audience" to
                    mapOf("inactive_days" to 7)
            )
        )) {
            assertEquals(
                extra.toString(), 7,
                parse(extra)?.inactiveDaysThreshold
            )
        }
        val stored = AnnouncementItem.fromJsonObject(
            JSONObject(
                "{\"id\":\"a1\",\"title\":\"T\"," +
                    "\"body\":\"B\"," +
                    "\"dailyMax\":2," +
                    "\"weeklyMax\":9," +
                    "\"urgent\":\"y\"," +
                    "\"once_only\":true}"
            )
        )
        assertEquals(2, stored?.maxShowsPerDay)
        assertEquals(9, stored?.maxShowsPerWeek)
        assertTrue(stored?.isUrgent == true)
        assertTrue(stored?.showOnce == true)
        val map = parse(emptyMap())!!
            .toFirestoreMap(nowMillis = now)
        for (key in listOf(
            "dailyMax", "shows_daily",
            "weekly-max", "once_only",
            "singleShow", "oneTimeShow"
        )) {
            assertTrue(key, map.containsKey(key))
        }
    }

    // F5: plus/minus/dot/exponent parity
    // across caps, manifest and volume.
    @Test
    fun signDotExponentParity() {
        fun cap(raw: Any?): Int =
            AnnouncementParser.parseBoundedInt(
                raw, minVal = -10, maxVal = 20,
                defaultVal = 3
            )
        fun manifestInt(raw: String): Int? =
            LocalDataSync.exactManifestInt(
                JSONObject("{\"version\":\"$raw\"}"),
                "version", 0
            )
        for (mark in listOf("\u271A", "\u2295")) {
            assertEquals(mark, 2, cap("${mark}2"))
            assertEquals(
                mark, 12, manifestInt("${mark}12")
            )
            assertEquals(
                mark, setOf(3, 4),
                combinedBookVolumeNumbers(
                    "jild 3${mark}4"
                )
            )
        }
        assertEquals(-2, cap("\u02D72"))
        assertEquals(-2, manifestInt("\u02D72"))
        assertNull(
            books().requestedVolume("jild \u02D7 2")
        )
        assertEquals(
            setOf(3, 4, 5),
            combinedBookVolumeNumbers("jild 3\u02D75")
        )
        for (mark in listOf(
            "\u16EC", "\u16ED", "\u205B",
            "\u205C", "\u205E", "\u2E2D"
        )) {
            assertEquals(mark, 2, cap("2${mark}0"))
            assertEquals(mark, 3, cap("2${mark}5"))
            assertEquals(
                mark, 12, manifestInt("12${mark}0")
            )
            assertNull(manifestInt("12${mark}5"))
            assertNull(
                mark,
                boundedBookVolumeNumber(
                    "جلد 2${mark}5"
                )
            )
            assertEquals(
                mark, 2,
                boundedBookVolumeNumber(
                    "جلد 2${mark}0"
                )
            )
        }
        for (mark in listOf(
            "\u1D31", "\u24A0", "\u24D4"
        )) {
            assertEquals(mark, 2, cap("2${mark}0"))
            assertEquals(mark, 20, cap("2${mark}1"))
            assertEquals(
                mark, 12, manifestInt("12${mark}0")
            )
            assertEquals(
                mark, 2,
                boundedBookVolumeNumber(
                    "جلد 2${mark}0"
                )
            )
            assertEquals(
                mark, 20,
                boundedBookVolumeNumber(
                    "جلد 2${mark}1"
                )
            )
            assertEquals(
                mark, 20,
                books().requestedVolume(
                    "jild 2${mark}1"
                )
            )
        }
        assertEquals(
            books().bookDedupKey(
                BookEntry(title = "Bahar jild 20")
            ),
            books().bookDedupKey(
                BookEntry(
                    title = "Bahar jild 2\u1D311"
                )
            )
        )
    }

    // F6: manifest aliases, first-present.
    @Test
    fun manifestAliases() {
        val sha = "a".repeat(64)
        val alias = LocalDataSync.parseManifest(
            "{\"versionNumber\":12,\"files\":{" +
                "\"starter\":{" +
                "\"fileUrl\":" +
                "\"https://example.com/s.json\"," +
                "\"fileSize\":100," +
                "\"digest\":\"$sha\"," +
                "\"entryCount\":{\"qaTotal\":1," +
                "\"notesTotal\":2," +
                "\"booksTotal\":3," +
                "\"duroodTotal\":4}}}}"
        )
        assertEquals(12, alias?.version)
        assertEquals(100, alias?.starter?.bytes)
        assertEquals(sha, alias?.starter?.sha256)
        assertEquals(1, alias?.starter?.qaCount)
        assertEquals(2, alias?.starter?.notesCount)
        assertEquals(3, alias?.starter?.booksCount)
        assertEquals(4, alias?.starter?.duroodCount)
        val alias2 = LocalDataSync.parseManifest(
            "{\"version_number\":13,\"files\":{" +
                "\"starter\":{" +
                "\"download_link\":" +
                "\"https://example.com/s.json\"," +
                "\"file_size\":200," +
                "\"sha_256\":\"$sha\"," +
                "\"counts\":{}," +
                "\"qaTotal\":4,\"notesTotal\":5," +
                "\"booksTotal\":6}}}"
        )
        assertEquals(13, alias2?.version)
        assertEquals(200, alias2?.starter?.bytes)
        assertEquals(4, alias2?.starter?.qaCount)
        val alias3 = LocalDataSync.parseManifest(
            "{\"revision\":14,\"files\":{" +
                "\"starter\":{" +
                "\"sourceUrl\":" +
                "\"https://example.com/s.json\"," +
                "\"contentLength\":300," +
                "\"digest\":\"$sha\"," +
                "\"revision\":14," +
                "\"counts\":{\"qa_total\":1," +
                "\"notes_total\":2," +
                "\"books_total\":3}}}}"
        )
        assertEquals(14, alias3?.version)
        assertEquals(300, alias3?.starter?.bytes)
        assertEquals(14, alias3?.starter?.version)
        // First present wins.
        assertNull(
            LocalDataSync.parseManifest(
                "{\"version\":0," +
                    "\"versionNumber\":12," +
                    "\"files\":{}}"
            )
        )
        val badBytes = LocalDataSync.parseManifest(
            "{\"version\":12,\"files\":{" +
                "\"starter\":{" +
                "\"url\":\"https://example.com/s.json\"," +
                "\"bytes\":0,\"fileSize\":100," +
                "\"sha256\":\"$sha\"," +
                "\"entries\":{\"qa\":1," +
                "\"notes\":2,\"books\":3}}}}"
        )
        assertNull(badBytes?.starter)
        assertTrue(
            badBytes?.rejectedKeys
                ?.contains("starter") == true
        )
    }

    // F7: created aliases, nested shapes,
    // wrapper; active keys/status/strings.
    @Test
    fun createdAtAndActiveFlag() {
        val seconds = 1_767_225_600L
        val millis = seconds * 1000L
        fun created(json: String): Long =
            LocalDataSync.parseCreatedAtMillis(
                JSONObject(json)
            )
        for (key in listOf(
            "editedAt", "creationDate",
            "createdDate", "date_created",
            "unixTime", "epochTime"
        )) {
            assertEquals(
                key, millis,
                created("{\"$key\":$seconds}")
            )
            assertEquals(
                key, millis,
                created("{\"$key\":$millis}")
            )
        }
        for (key in listOf("timestampMs", "timeMs")) {
            assertEquals(
                key, millis,
                created("{\"$key\":$millis}")
            )
        }
        for (key in listOf(
            "unixSeconds", "epoch_sec"
        )) {
            assertEquals(
                key, millis,
                created(
                    "{\"createdAt\":{\"$key\":" +
                        "$seconds}}"
                )
            )
        }
        for (key in listOf(
            "micros", "microseconds"
        )) {
            assertEquals(
                key, millis,
                created(
                    "{\"createdAt\":{\"$key\":" +
                        "${millis * 1000L}}}"
                )
            )
        }
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{" +
                    "\"\$numberInt\":\"$seconds\"}}"
            )
        )
        assertEquals(
            millis,
            created(
                "{\"createdAt\":{" +
                    "\"\$numberInt\":$millis}}"
            )
        )

        fun active(json: String): Boolean =
            LocalDataSync.parseActiveFlag(
                JSONObject(json)
            )
        for (json in listOf(
            "{\"isVisible\":false}",
            "{\"isHidden\":true}",
            "{\"isDisabled\":true}",
            "{\"is-active\":false}",
            "{\"is-enabled\":false}",
            "{\"is-published\":false}",
            "{\"status\":\"offline\"}"
        )) {
            assertFalse(json, active(json))
        }
        for (status in listOf(
            "online", "available", "open",
            "public", "ready", "confirmed",
            "verified"
        )) {
            assertTrue(
                status,
                active("{\"status\":\"$status\"}")
            )
        }
        for (json in listOf(
            "{\"isVisible\":true}",
            "{\"isHidden\":false}",
            "{\"isDisabled\":false}",
            "{\"is-active\":true}",
            "{\"is-enabled\":true}",
            "{\"is-published\":true}",
            "{\"active\":\"ok\"}",
            "{\"active\":\"online\"}",
            "{\"active\":\"public\"}",
            "{\"active\":\"live\"}",
            "{}"
        )) {
            assertTrue(json, active(json))
        }
    }

    // F8: Gemini comment masking, id keys,
    // string separators.
    @Test
    fun geminiCommentsKeysSeparators() {
        for (raw in listOf(
            ";; [\"shell\"]\n[\"item_1\"]",
            "% [\"shell\"]\n[\"item_1\"]",
            "{- [\"shell\"] -} [\"item_1\"]",
            "(* [\"shell\"] *) [\"item_1\"]",
            "[\"item_1\" {-] -}]",
            "[\"item_1\" (*] *)]",
            "[\"item_1\" ;;]\n]",
            "[\"item_1\" %]\n]"
        )) {
            assertEquals(
                raw, listOf("item_1"),
                GeminiBookSuggest.parseTitles(raw)
            )
        }
        // String content is never masked.
        for (raw in listOf(
            "a;;b", "100%", "a{-b", "a(*b"
        )) {
            assertEquals(
                raw, listOf(raw),
                GeminiBookSuggest.parseTitles(
                    "[\"$raw\"]"
                )
            )
        }
        for (key in listOf(
            "results", "matches", "candidates",
            "choices", "picks", "book_titles",
            "suggestedTitles", "selectedIds",
            "resultIds"
        )) {
            assertEquals(
                key, listOf("item_1"),
                GeminiBookSuggest.parseUnderstood(
                    "{\"terms\":[\"wuzu\"]," +
                        "\"$key\":[\"item_1\"]}",
                    setOf("item_1")
                ).ids
            )
        }
        // A shell alias never shadows a real
        // one behind it.
        assertEquals(
            listOf("item_1"),
            GeminiBookSuggest.parseUnderstood(
                "{\"terms\":[\"wuzu\"]," +
                    "\"results\":[\"...\"]," +
                    "\"selectedIds\":[\"item_1\"]}",
                setOf("item_1")
            ).ids
        )
        for (sep in listOf(
            "\t", "\u2022", "\u00B7",
            "\uFF1B", "\uFF0B"
        )) {
            val parsed =
                GeminiBookSuggest.parseUnderstood(
                    "{\"terms\":\"wuzu${sep}namaz\"," +
                        "\"ids\":\"item_1${sep}item_2\"}",
                    setOf("item_1", "item_2")
                )
            assertEquals(
                sep, listOf("wuzu", "namaz"),
                parsed.terms
            )
            assertEquals(
                sep, listOf("item_1", "item_2"),
                parsed.ids
            )
        }
    }

    // F9: darja separators, third/3rd
    // darja, year number three, saal
    // spellings, tokens.
    @Test
    fun darjaForms() {
        for ((raw, expected) in listOf(
            "year@3" to "خاصہ اول",
            "year&3" to "خاصہ اول",
            "year*3" to "خاصہ اول",
            "year%3" to "خاصہ اول",
            "year;3" to "خاصہ اول",
            "year,3" to "خاصہ اول",
            "darja@3" to "خاصہ اول",
            "saal&3" to "خاصہ اول",
            "درجہ@۳" to "خاصہ اول",
            "سال%۳" to "خاصہ اول",
            "third darja" to "خاصہ اول",
            "3rd darja" to "خاصہ اول",
            "third saal" to "خاصہ اول",
            "3rd saal" to "خاصہ اول",
            "year number three" to "خاصہ اول",
            "saal number teen" to "خاصہ اول",
            "darja number three" to "خاصہ اول",
            "pehlay saal" to "عامہ اول",
            "doosray saal" to "عامہ دوم",
            "teesray saal" to "خاصہ اول",
            "chauthay saal" to "خاصہ دوم",
            "panchway saal" to "عالیہ اول",
            "saatway saal" to "عالمیہ اول",
            "panchvin saal" to "عالیہ اول",
            "saatvin saal" to "عالمیہ اول",
            "aathvin saal" to "عالمیہ دوم"
        )) {
            assertEquals(
                raw, expected, books().parseDarja(raw)
            )
        }
        for (word in listOf(
            "pehlay", "doosray", "teesray",
            "chauthay", "panchway", "saatway",
            "panchvin", "saatvin", "aathvin",
            "one", "two", "four", "five",
            "six", "seven", "eight", "ek",
            "char", "paanch", "chhe", "saat",
            "aath"
        )) {
            assertTrue(
                word,
                books().parseSmartFilters(
                    "$word saal ki kitab", null
                ).bookTokens.none {
                    it == word || it == "saal"
                }
            )
        }
        assertNull(books().parseDarja("year@9"))
        assertNull(
            books().parseDarja("year number nine")
        )
    }

    // F10: audience and type synonyms,
    // BOOK_WORDS parity. khawateen/men/
    // women and bare kitaab stay out.
    @Test
    fun audienceAndType() = runBlocking {
        for (word in listOf("talibaan", "talibaon")) {
            assertEquals(
                word, "boys",
                books().parseAudience(word)
            )
            assertEquals(
                word, "boys",
                LocalDataSync
                    .canonicalImportAudience(word)
            )
        }
        for (word in listOf(
            "taalibatein", "banatein"
        )) {
            assertEquals(
                word, "girls",
                books().parseAudience(word)
            )
            assertEquals(
                word, "girls",
                LocalDataSync
                    .canonicalImportAudience(word)
            )
        }
        assertNull(books().parseAudience("khawateen"))
        assertNull(books().parseAudience("men"))
        assertNull(books().parseAudience("women"))
        db.localBookDao().insertAll(
            listOf("taalibatein", "talibaan")
                .mapIndexed { i, audience ->
                    LocalBookEntity(
                        id = "aud_$i", title = "کتاب",
                        darja = "خاصہ اول",
                        audience = audience
                    )
                }
        )
        val girlsFetched = db.localBookDao()
            .searchAudienceDarja(
                buildAudienceDarjaQuery(
                    "خاصہ اول", null, "girls",
                    BookRepository.GIRLS_AUDIENCE_WORDS,
                    50
                )
            ).map { it.id }.toSet()
        assertTrue(girlsFetched.contains("aud_0"))
        assertFalse(girlsFetched.contains("aud_1"))

        for ((raw, expected) in listOf(
            "kitabein" to "book",
            "kitabain" to "book",
            "kitaabon" to "book",
            "کتابوں" to "book",
            "sharhain" to "sharh",
            "sharhon" to "sharh",
            "شرحوں" to "sharh",
            "exam paper" to "past_paper",
            "model paper" to "past_paper",
            "guess paper" to "past_paper",
            "old paper" to "past_paper",
            "sawal-naama" to "past_paper"
        )) {
            assertEquals(
                raw, expected, canonicalBookType(raw)
            )
            assertEquals(
                raw, expected,
                LocalDataSync.canonicalImportType(raw)
            )
        }
        for (raw in listOf(
            "sharhain", "sharhon", "شرحوں",
            "exam paper", "model paper",
            "guess paper", "old paper",
            "sawal-naama"
        )) {
            assertEquals(
                raw,
                canonicalBookType(raw),
                books().requestedType(raw)
            )
        }
        // Bare book words ask no hard filter.
        assertNull(books().requestedType("kitabein"))
        assertNull(books().requestedType("kitaab"))
        assertTrue(
            books().parseSmartFilters(
                "bahar kitabein ke notes", null
            ).bookTokens.none { it == "kitabein" }
        )
        for (word in listOf(
            "kutub", "ebook", "sharhein",
            "sawalnama", "نوٹوں"
        )) {
            assertTrue(word, isBookRequest(word))
        }
    }

    // F11: language prefixes/spellings,
    // config keys, ai keys, separators.
    @Test
    fun languageForms() {
        for ((raw, expected) in listOf(
            "medium of education urdu" to "ur",
            "medium of education roman urdu"
                to "ur",
            "language of learning urdu" to "ur",
            "language of learning roman urdu"
                to "ur",
            "school language urdu" to "ur",
            "class language urdu" to "ur",
            "wasila taleem urdu" to "ur",
            "taleem ka zariya urdu" to "ur",
            "taleem ka zariya roman urdu"
                to "ur",
            "angreeji" to "en",
            "arbic" to "ar",
            "urduu" to "ur"
        )) {
            assertEquals(
                raw, expected,
                LocalDataSync.canonicalImportLanguage(raw)
            )
            assertEquals(
                raw, expected,
                canonicalConfigLanguage(raw)
            )
        }
        assertNull(
            canonicalConfigLanguage(
                "medium of education urdu class"
            )
        )
        assertNull(
            canonicalConfigLanguage(
                "school language urdu class"
            )
        )
        for (key in listOf(
            "supported_locales",
            "available_languages",
            "supported-locales",
            "languageCodes",
            "supported_langs"
        )) {
            assertEquals(
                key, listOf("ur"),
                parseQaConfigData(
                    mapOf(key to listOf("urdu"))
                ).languages
            )
        }
        for (key in listOf(
            "useAi", "gemini_enabled",
            "enable_ai"
        )) {
            assertFalse(
                key,
                parseQaConfigData(
                    mapOf(key to false)
                ).aiEnabled
            )
        }
        assertTrue(
            parseQaConfigData(
                mapOf(
                    "aiEnabled" to true,
                    "useAi" to false
                )
            ).aiEnabled
        )
        for (raw in listOf(
            "ur~en", "ur\u2022en",
            "ur\u00B7en", "ur\\en"
        )) {
            assertEquals(
                raw, listOf("ur", "en"),
                parseQaConfigData(
                    mapOf("languages" to raw)
                ).languages
            )
        }
    }

    // F12: hawala labels and separators.
    @Test
    fun hawalaLabelsSeparators() {
        for (raw in listOf(
            "Refs: کتاب",
            "Cited: کتاب",
            "See: کتاب",
            "Vide: کتاب",
            "foot-note: کتاب",
            "end-note: کتاب",
            "source list: کتاب",
            "المصادر: کتاب",
            "الحواشی: کتاب",
            "Refs number: کتاب",
            "source list number: کتاب",
            "المصادر رقم: کتاب",
            "الحواشی نمبر: کتاب"
        )) {
            assertEquals(
                raw, "کتاب",
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
        for (sep in listOf(
            "\u205B", "\u205C", "\u205E",
            "\u2E2D", "\u16EC", "\u16ED"
        )) {
            assertEquals(
                sep, "کتاب",
                LocalDataSync.boundedHawalaReference(
                    "حوالہ${sep}کتاب"
                )
            )
        }
        // Bare-label content guards.
        for (raw in listOf(
            "See book is here",
            "Cited book is here",
            "Refs book is here",
            "المصادر کتاب",
            "الحواشی کتاب"
        )) {
            assertEquals(
                raw, raw,
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
    }

    // F13: volume range spellings digit +
    // ordinal + dedup; • · 、 。 lists.
    @Test
    fun volumeRangeSpellingsAndLists() {
        for (raw in listOf(
            "jild 3 se-leykar 5 tak",
            "jild 3 se leykar 5 tak",
            "jild 3 ley-kar 5 tak"
        )) {
            assertEquals(
                raw, setOf(3, 4, 5),
                combinedBookVolumeNumbers(raw)
            )
            assertNull(raw, boundedBookVolumeNumber(raw))
            assertEquals(
                raw, raw, normalizeBookVolume(raw)
            )
            assertEquals(
                raw, setOf(3, 4, 5),
                titleCombinedBookVolumeNumbers(
                    "Bahar $raw"
                )
            )
            assertEquals(
                raw, setOf(3, 4, 5),
                books().volumeNumbers(
                    BookEntry(title = "Bahar $raw")
                )
            )
            assertNull(raw, books().requestedVolume(raw))
            assertEquals(
                raw,
                books().bookDedupKey(
                    BookEntry(title = "Bahar jild 3-5")
                ),
                books().bookDedupKey(
                    BookEntry(title = "Bahar $raw")
                )
            )
        }
        for (raw in listOf(
            "hissa awwal se-leykar soum tak",
            "hissa awwal se leykar soum tak",
            "hissa awwal ley-kar soum tak",
            "awwal se-leykar soum tak hissa"
        )) {
            assertEquals(
                raw, setOf(1, 2, 3),
                ordinalPairBookVolumeNumbers(raw)
            )
            assertEquals(
                raw,
                books().bookDedupKey(
                    BookEntry(
                        title = "Bahar part first-third"
                    )
                ),
                books().bookDedupKey(
                    BookEntry(
                        title = "Bahar $raw"
                    )
                )
            )
        }
        assertEquals(
            3,
            books().requestedVolume(
                "jild 3 se-leykar aaya"
            )
        )
        for (sep in listOf(
            "\u2022", "\u00B7", "\u3001", "\u3002"
        )) {
            val raw = "jild 3${sep}4"
            assertEquals(
                raw, setOf(3, 4),
                combinedBookVolumeNumbers(raw)
            )
            assertNull(raw, boundedBookVolumeNumber(raw))
            assertEquals(
                raw, setOf(3, 4),
                books().volumeNumbers(
                    BookEntry(title = "Bahar $raw")
                )
            )
            assertNull(raw, books().requestedVolume(raw))
            assertEquals(
                raw,
                books().bookDedupKey(
                    BookEntry(title = "Bahar jild 3/4")
                ),
                books().bookDedupKey(
                    BookEntry(title = "Bahar $raw")
                )
            )
        }
        // Ordinal list + dedup parity.
        assertEquals(
            setOf(1, 3),
            ordinalPairBookVolumeNumbers(
                "hissa awwal\u2022soum"
            )
        )
        assertEquals(
            books().bookDedupKey(
                BookEntry(
                    title = "Bahar part first/third"
                )
            ),
            books().bookDedupKey(
                BookEntry(
                    title = "Bahar hissa awwal\u2022soum"
                )
            )
        )
        // Integral decimal beside a zero and
        // the ASCII comma stay as before.
        assertEquals(
            2,
            boundedBookVolumeNumber("جلد 2\u20220")
        )
        assertTrue(
            combinedBookVolumeNumbers("jild 3,4")
                .isEmpty()
        )
    }
}
