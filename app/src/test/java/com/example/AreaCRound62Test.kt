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

// Round 62 Area C regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound62Test {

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


    // F1: trailing garbage / second
    // root / bare literal, string or
    // number after the root poisons
    // the parent whole; whitespace,
    // comments and a truncated scan
    // stay legit.
    @Test
    fun arrayTrailingGarbagePoison() {
        fun arrayStamp(
            raw: String,
            maxScanChars: Int = raw.length
        ): Long? =
            OrderedIdListStore
                .boundedJsonFieldStampMax(
                    raw, setOf("timestamps"),
                    fieldDepth = 1,
                    maxScanChars = maxScanChars,
                    arrayStampFields =
                        setOf("timestamps")
                )["timestamps"] ?: 0L
        for (raw in listOf(
            "{\"timestamps\":[$now]} garbage",
            "{\"timestamps\":[$now]}{\"x\":1}",
            "{\"timestamps\":[$now]} [1]",
            "{\"timestamps\":[$now]} true",
            "{\"timestamps\":[$now]} \"x\"",
            "{\"timestamps\":[$now]} 123",
            "{\"timestamps\":[$now]}}",
            "[{\"timestamps\":[$now]}] extra"
        )) {
            assertEquals(raw, 0L, arrayStamp(raw))
        }
        for (raw in listOf(
            "{\"timestamps\":[$now]}",
            "{\"timestamps\":[$now]}   ",
            "{\"timestamps\":[$now]} // note",
            "{\"timestamps\":[$now]} /* note */"
        )) {
            assertEquals(raw, now, arrayStamp(raw))
        }
        val mega = "{\"timestamps\":[$now]}" +
            " garbage"
        assertEquals(
            now,
            arrayStamp(
                mega,
                maxScanChars =
                    mega.indexOf('}') + 1
            )
        )
    }

    // F2: U+275B-U+2760 parity —
    // linkify stop, validator reject,
    // hawala wrap (low closer too),
    // ordinal dedup.
    @Test
    fun bracketLinkifyValidatorParity() {
        for (mark in listOf(
            "\u275B", "\u275C", "\u275D",
            "\u275E", "\u275F", "\u2760"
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
            "\u275B" to "\u275C",
            "\u275B" to "\u275F",
            "\u275D" to "\u275E",
            "\u275D" to "\u2760"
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
        assertTrue(
            isValidHttpUrlWithHost(
                "https://example.com/a_(b)"
            )
        )
    }

    // F3: FCM delete/pause verbs, sync
    // forms, form keys, unicode-space
    // and slash/dot separators.
    // deactivate untouched (owner).
    @Test
    fun fcmForms() {
        for (sep in listOf(
            "\u202F", "\u2007", "\u2000",
            "\u2001", "\u2002", "\u2003",
            "\u2004", "\u2005", "\u2006",
            "\u2008", "\u2009", "\u200A",
            "\u205F", "\u00AD", "\u2212",
            "\uFF0D", "\uFF0F", "\u2044",
            "\u2215", "\u2024", "\uFF0E",
            "\u3002"
        )) {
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
            "operation_type", "operationType",
            "instruction_type",
            "instructionType", "task_type",
            "taskType"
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
            "eradicate" to "eradicated",
            "exterminate" to "exterminated",
            "vaporize" to "vaporized",
            "scrap" to "scrapped",
            "nuke" to "nuked"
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
        for (type in listOf(
            "mothball", "mothballed",
            "announcement_mothballed",
            "announcement_mothball",
            "mothball_announcement"
        )) {
            assertEquals(
                type, "paused",
                fcmRetractKind(
                    mapOf("type" to type)
                )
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
            "sync_latest", "pull_latest",
            "refresh_latest", "fetch_latest",
            "check_for_updates"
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
        assertFalse(
            fcmSyncRequested(mapOf("sync" to "maybe"))
        )
    }

    // F4: cap aliases and weekly twins,
    // once forms, urgent keys, targeting
    // keys; stored-copy and merge-delete
    // parity (all sites, snake/kebab).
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
            "displaysDaily", "frequencyDaily", "dailyFrequency",
            "displays_daily", "frequency_daily", "daily_frequency",
            "displays-daily", "frequency-daily", "daily-frequency"
        )) {
            assertEquals(
                key, 2,
                parse(mapOf(key to 2))?.maxShowsPerDay
            )
        }
        for (key in listOf(
            "displaysWeekly", "frequencyWeekly", "weeklyFrequency",
            "displays_weekly", "frequency_weekly", "weekly_frequency",
            "displays-weekly", "frequency-weekly", "weekly-frequency"
        )) {
            assertEquals(
                key, 9,
                parse(mapOf(key to 9))?.maxShowsPerWeek
            )
        }
        for (key in listOf(
            "displayOnceOnly", "oneDisplay", "onlyOneDisplay",
            "onceEver", "display_once_only", "one_display",
            "only_one_display", "once_ever", "display-once-only",
            "one-display", "only-one-display", "once-ever"
        )) {
            assertTrue(
                key,
                parse(mapOf(key to true))?.showOnce ==
                    true
            )
        }
        for (key in listOf(
            "urgentFlag", "priorityUrgent", "highestPriority",
            "maxPriority", "criticalPriority", "isEmergency",
            "urgent_flag", "priority_urgent", "highest_priority",
            "max_priority", "critical_priority", "is_emergency",
            "urgent-flag", "priority-urgent", "highest-priority",
            "max-priority", "critical-priority", "is-emergency"
        )) {
            assertTrue(
                key,
                parse(mapOf(key to true))?.isUrgent ==
                    true
            )
        }
        for (key in listOf(
            "inactiveAfterDays", "daysSinceVisit", "lastActiveDays",
            "daysAway", "awayDays", "dormantDays",
            "daysDormant", "inactivityThreshold", "idleThreshold",
            "absentThreshold", "inactive_after_days", "days_since_visit",
            "last_active_days", "days_away", "away_days",
            "dormant_days", "days_dormant", "inactivity_threshold",
            "idle_threshold", "absent_threshold", "inactive-after-days",
            "days-since-visit", "last-active-days", "days-away",
            "away-days", "dormant-days", "days-dormant",
            "inactivity-threshold", "idle-threshold", "absent-threshold"
        )) {
            assertEquals(
                key, 7,
                parse(
                    mapOf(
                        "targeting" to mapOf(key to 7)
                    )
                )?.inactiveDaysThreshold
            )
            assertEquals(
                key, 7,
                parse(
                    mapOf(
                        "audience" to mapOf(key to 7)
                    )
                )?.inactiveDaysThreshold
            )
            assertEquals(
                key, 7,
                parse(mapOf(key to 7))
                    ?.inactiveDaysThreshold
            )
        }
        val stored = AnnouncementItem.fromJsonObject(
            JSONObject(
                "{\"id\":\"a1\",\"title\":\"T\"," +
                    "\"body\":\"B\"," +
                    "\"displaysDaily\":2," +
                    "\"displaysWeekly\":9," +
                    "\"urgentFlag\":true," +
                    "\"onceEver\":true," +
                    "\"idleThreshold\":7}"
            )
        )
        assertEquals(2, stored?.maxShowsPerDay)
        assertEquals(9, stored?.maxShowsPerWeek)
        assertTrue(stored?.isUrgent == true)
        assertTrue(stored?.showOnce == true)
        assertEquals(7, stored?.inactiveDaysThreshold)
        val map = parse(emptyMap())!!
            .toFirestoreMap(nowMillis = now)
        for (key in listOf(
            "displaysDaily", "daily_frequency",
            "displays-weekly",
            "onceEver", "one_display",
            "urgentFlag", "is-emergency",
            "idleThreshold",
            "days_since_visit"
        )) {
            assertTrue(key, map.containsKey(key))
        }
    }

    // F5: plus/minus parity across
    // caps, manifest and volume;
    // U+2091 exponent volume parity.
    // U+24E0 / U+1D4A are not e.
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
        for (mark in listOf(
            "\u2A23", "\u2A24", "\u2A25",
            "\u2A26", "\u2A27", "\u2A28"
        )) {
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
        for (mark in listOf("\u2A29")) {
            assertEquals(mark, -2, cap("${mark}2"))
            assertEquals(
                mark, -2, manifestInt("${mark}2")
            )
            assertNull(
                mark,
                books().requestedVolume(
                    "jild $mark 2"
                )
            )
            assertEquals(
                mark, setOf(3, 4, 5),
                combinedBookVolumeNumbers(
                    "jild 3${mark}5"
                )
            )
            assertEquals(
                mark, setOf(1, 2, 3),
                ordinalPairBookVolumeNumbers(
                    "hissa awwal${mark}soum"
                )
            )
        }
        for (mark in listOf("\u2091")) {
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
                    title = "Bahar jild 2\u20911"
                )
            )
        )
        // Circled q / schwa never read
        // as the exponent letter.
        for (mark in listOf("\u24E0", "\u1D4A")) {
            assertNull(manifestInt("12${mark}0"))
            assertNull(
                mark,
                boundedBookVolumeNumber(
                    "جلد 2${mark}0"
                )
            )
        }
    }

    // F6: manifest aliases, twins,
    // first-present-wins.
    @Test
    fun manifestAliases() {
        val sha = "a".repeat(64)
        val alias = LocalDataSync.parseManifest(
            "{\"manifestNumber\":12,\"files\":{" +
                "\"starter\":{" +
                "\"contentUrl\":" +
                "\"https://example.com/s.json\"," +
                "\"payloadBytes\":100," +
                "\"fileHash\":\"$sha\"," +
                "\"entries\":{\"qa\":1," +
                "\"notes\":2,\"books\":3}}}}"
        )
        assertEquals(12, alias?.version)
        assertEquals(100, alias?.starter?.bytes)
        assertEquals(sha, alias?.starter?.sha256)
        val alias2 = LocalDataSync.parseManifest(
            "{\"release_version\":13,\"files\":{" +
                "\"starter\":{" +
                "\"bundle_url\":" +
                "\"https://example.com/s.json\"," +
                "\"byte_length\":200," +
                "\"checksum_sha256\":\"$sha\"," +
                "\"buildVersion\":13," +
                "\"entries\":{\"qa\":1," +
                "\"notes\":2,\"books\":3}}}}"
        )
        assertEquals(13, alias2?.version)
        assertEquals(200, alias2?.starter?.bytes)
        assertEquals(13, alias2?.starter?.version)
        val alias3 = LocalDataSync.parseManifest(
            "{\"dataset-version\":14,\"files\":{" +
                "\"starter\":{" +
                "\"package-url\":" +
                "\"https://example.com/s.json\"," +
                "\"download-size\":300," +
                "\"hash-sha256\":\"$sha\"," +
                "\"entries\":{\"qa\":1," +
                "\"notes\":2,\"books\":3}}}}"
        )
        assertEquals(14, alias3?.version)
        assertEquals(300, alias3?.starter?.bytes)
        val alias4 = LocalDataSync.parseManifest(
            "{\"bundleVersion\":15,\"files\":{" +
                "\"starter\":{" +
                "\"url\":\"https://example.com/s.json\"," +
                "\"downloadSize\":400," +
                "\"digestSha256\":\"$sha\"," +
                "\"entries\":{\"qa\":1," +
                "\"notes\":2,\"books\":3}}}}"
        )
        assertEquals(15, alias4?.version)
        assertEquals(400, alias4?.starter?.bytes)
        // First present wins.
        assertNull(
            LocalDataSync.parseManifest(
                "{\"version\":0," +
                    "\"manifestNumber\":12," +
                    "\"files\":{}}"
            )
        )
        val badBytes = LocalDataSync.parseManifest(
            "{\"version\":12,\"files\":{" +
                "\"starter\":{" +
                "\"url\":\"https://example.com/s.json\"," +
                "\"bytes\":0,\"payloadBytes\":100," +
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

    // F7: created aliases, nested
    // micros/seconds; active
    // keys/inverse/status/strings.
    @Test
    fun createdAtAndActiveFlag() {
        val seconds = 1_767_225_600L
        val millis = seconds * 1000L
        fun created(json: String): Long =
            LocalDataSync.parseCreatedAtMillis(
                JSONObject(json)
            )
        for (key in listOf(
            "createdTime", "created-time"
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
        for (key in listOf(
            "unixMicros", "unix_micros"
        )) {
            assertEquals(
                key, millis,
                created(
                    "{\"createdAt\":{\"$key\":" +
                        "${millis * 1_000L}}}"
                )
            )
        }
        assertEquals(
            millis,
            created(
                "{\"createdAt\":" +
                    "{\"timestamp_seconds\":" +
                    "$seconds}}"
            )
        )

        fun active(json: String): Boolean =
            LocalDataSync.parseActiveFlag(
                JSONObject(json)
            )
        for (status in listOf(
            "in_operation", "on_air",
            "functioning"
        )) {
            assertTrue(
                status,
                active("{\"status\":\"$status\"}")
            )
            assertTrue(
                status,
                active("{\"active\":\"$status\"}")
            )
        }
        for (key in listOf(
            "enabledFlag", "liveFlag",
            "availableFlag", "currentlyActive",
            "enabled_flag", "live_flag",
            "available_flag",
            "currently_active"
        )) {
            assertFalse(
                key, active("{\"$key\":false}")
            )
            assertTrue(
                key, active("{\"$key\":true}")
            )
        }
        for (key in listOf(
            "isRemoved", "isBanned",
            "isOffline", "isDraft",
            "is_removed", "is_banned",
            "is_offline", "is_draft"
        )) {
            assertFalse(
                key, active("{\"$key\":true}")
            )
            assertTrue(
                key, active("{\"$key\":false}")
            )
        }
        assertTrue(active("{}"))
    }

    // F8: Gemini comment masking
    // (nested blocks too), keys,
    // string separators. ASCII dot
    // stays one value.
    @Test
    fun geminiCommentsKeysSeparators() {
        for (raw in listOf(
            "#[ [\"shell\"] ]# [\"item_1\"]",
            "#| [\"shell\"] |# [\"item_1\"]",
            "{{-- [\"shell\"] --}} [\"item_1\"]",
            "{* [\"shell\"] *} [\"item_1\"]",
            "%{ [\"shell\"] %} [\"item_1\"]",
            "#= [\"shell\"] #= [\"x\"] =# " +
                "[\"shell3\"] =# [\"item_1\"]",
            "{- [\"shell\"] {- [\"x\"] -} " +
                "[\"shell3\"] -} [\"item_1\"]",
            "(* [\"shell\"] (* [\"x\"] *) " +
                "[\"shell3\"] *) [\"item_1\"]",
            "/+ [\"shell\"] /+ [\"x\"] +/ " +
                "[\"shell3\"] +/ [\"item_1\"]",
            "#[ [\"shell\"] #[ [\"x\"] ]# " +
                "[\"shell3\"] ]# [\"item_1\"]",
            "#| [\"shell\"] #| [\"x\"] |# " +
                "[\"shell3\"] |# [\"item_1\"]",
            "[\"item_1\" #[ ] ]#]",
            "[\"item_1\" #| ] |#]",
            "[\"item_1\" {{--] --}}]",
            "[\"item_1\" {*] *}]",
            "[\"item_1\" %{] %}]",
            "#[[ [\"shell\"] ]] [\"item_1\"]"
        )) {
            assertEquals(
                raw, listOf("item_1"),
                GeminiBookSuggest.parseTitles(raw)
            )
        }
        // String content is never masked.
        for (raw in listOf(
            "a#[b", "a#|b", "a{{--b",
            "a{*b", "a%{b"
        )) {
            assertEquals(
                raw, listOf(raw),
                GeminiBookSuggest.parseTitles(
                    "[\"$raw\"]"
                )
            )
        }
        for (key in listOf(
            "searchPhrases", "keyTerms",
            "themes", "search_phrases",
            "key_terms"
        )) {
            assertEquals(
                key, listOf("wuzu"),
                GeminiBookSuggest.parseUnderstood(
                    "{\"$key\":[\"wuzu\"]," +
                        "\"ids\":[\"item_1\"]}",
                    setOf("item_1")
                ).terms
            )
        }
        for (key in listOf(
            "suggestedIds", "recommendedIds",
            "rankedTitles", "orderedTitles",
            "topIds", "relevantIds",
            "relevantTitles", "matchingIds",
            "finalIds", "outputIds",
            "suggested_ids",
            "recommended_ids",
            "ranked_titles",
            "ordered_titles", "top_ids",
            "relevant_ids",
            "relevant_titles",
            "matching_ids", "final_ids",
            "output_ids"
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
                    "\"suggestedIds\":[\"...\"]," +
                    "\"outputIds\":[\"item_1\"]}",
                setOf("item_1")
            ).ids
        )
        for (sep in listOf(
            "\u061F", "\u061B", "\uFF01",
            "\uFF1F", "\uFF04", "\uFF05",
            "\uFF20", "\uFF03", "\uFF1D",
            "\u3001", "\u3002"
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
        val dotted =
            GeminiBookSuggest.parseUnderstood(
                "{\"terms\":\"wuzu.namaz\"," +
                    "\"ids\":\"item_1.item_2\"}",
                setOf("item_1", "item_2")
            )
        assertEquals(
            listOf("wuzu.namaz"), dotted.terms
        )
        assertTrue(dotted.ids.isEmpty())
    }

    // F9: chotha/panchwan/chhatha/
    // saatwa/aathwan darja and
    // year{3} separators.
    @Test
    fun darjaForms() {
        for ((raw, expected) in listOf(
            "chotha darja" to "خاصہ دوم",
            "panchwan darja" to "عالیہ اول",
            "chhatha darja" to "عالیہ دوم",
            "saatwa darja" to "عالمیہ اول",
            "aathwan darja" to "عالمیہ دوم",
            "chhatha saal" to "عالیہ دوم",
            "aathwan saal" to "عالمیہ دوم",
            "year{3}" to "خاصہ اول",
            "darja{3}" to "خاصہ اول",
            "saal{3}" to "خاصہ اول",
            "درجہ{۳}" to "خاصہ اول",
            "سال{۳}" to "خاصہ اول"
        )) {
            assertEquals(
                raw, expected, books().parseDarja(raw)
            )
        }
        for (word in listOf(
            "chotha", "panchwan", "chhatha",
            "saatwa", "aathwan"
        )) {
            assertTrue(
                word,
                books().parseSmartFilters(
                    "$word darja ki kitab", null
                ).bookTokens.none {
                    it == word || it == "darja"
                }
            )
        }
        assertNull(books().parseDarja("year{9}"))
        assertNull(books().parseDarja("year{2023}"))
    }

    // F10: audience and type synonyms,
    // BOOK_WORDS parity, DAO parity.
    // khawateen/men/women and bare
    // kitaab stay out (owner).
    @Test
    fun audienceAndType() = runBlocking {
        for (word in listOf(
            "bachon", "bache", "bachcha"
        )) {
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
        for (word in listOf("bachion")) {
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
            listOf("bachion", "bachon")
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
            "shuroh" to "sharh",
            "hawashii" to "sharh"
        )) {
            assertEquals(
                raw, expected, canonicalBookType(raw)
            )
            assertEquals(
                raw, expected,
                LocalDataSync.canonicalImportType(raw)
            )
            assertTrue(raw, isBookRequest(raw))
            assertEquals(
                raw,
                canonicalBookType(raw),
                books().requestedType(raw)
            )
        }
        // Bare book words ask no hard filter.
        assertNull(books().requestedType("kitaab"))
        assertTrue(
            books().parseSmartFilters(
                "bahar shuroh ke notes", null
            ).bookTokens.none { it == "shuroh" }
        )
    }

    // F11: language prefix/spellings,
    // config keys, ai keys (OFF honoured,
    // canonical guard).
    @Test
    fun languageForms() {
        for ((raw, expected) in listOf(
            "تعلیمی زبان اردو" to "ur",
            "تعلیمی زبان رومن اردو" to "ur",
            "تعلیمی زبان roman urdu" to "ur"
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
        // Cluster C reclassify: pukhtoo is
        // ps on IMPORT only. Config
        // languages are ur/en/ar by design
        // (canonicalConfigLanguage filters
        // to those three; R47 pashto-af and
        // R49 پښتو assert config null, and
        // R61 pakhtoo / R63 pukhtu /
        // R64 pushtu assert import ps
        // only) — expecting ps from the
        // config path contradicted that
        // decision.
        assertEquals(
            "ps",
            LocalDataSync
                .canonicalImportLanguage("pukhtoo")
        )
        assertNull(canonicalConfigLanguage("pukhtoo"))
        assertNull(
            canonicalConfigLanguage(
                "تعلیمی زبان اردو class"
            )
        )
        for (key in listOf(
            "allowedLocales",
            "permittedLocales",
            "allowed_locales",
            "permitted_locales",
            "allowed-locales",
            "permitted-locales"
        )) {
            assertEquals(
                key, listOf("ur"),
                parseQaConfigData(
                    mapOf(key to listOf("urdu"))
                ).languages
            )
        }
        for (key in listOf(
            "geminiSwitch", "aiToggle",
            "gemini_switch", "ai_toggle",
            "gemini-switch", "ai-toggle"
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
                    "geminiSwitch" to false
                )
            ).aiEnabled
        )
    }

    // F12: hawala labels and separators.
    @Test
    fun hawalaLabelsSeparators() {
        for (raw in listOf(
            "Suggested reading: کتاب",
            "Recommended reading: کتاب",
            "Selected references: کتاب",
            "Additional references: کتاب",
            "Cited works: کتاب",
            "المآخذ: کتاب",
            "المنابع: کتاب",
            "فہرست مراجع: کتاب",
            "قائمة المراجع: کتاب",
            "Suggested reading number: کتاب",
            "Cited works number: کتاب",
            "المآخذ رقم: کتاب",
            "قائمة المراجع نمبر: کتاب"
        )) {
            assertEquals(
                raw, "کتاب",
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
        for (sep in listOf(
            "\u2034", "\u2057", "\u0703",
            "\u0704", "\u0705", "\u0706",
            "\u0707", "\u0708", "\u0709",
            "\u060D"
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
            "Suggested reading book is here",
            "Cited works book is here",
            "المآخذ کتاب",
            "المنابع کتاب"
        )) {
            assertEquals(
                raw, raw,
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
    }

    // F13: volume range spellings digit +
    // ordinal + dedup; < > backtick
    // lists. ~ stays a range, the
    // ASCII comma stays unsafe.
    @Test
    fun volumeRangeSpellingsAndLists() {
        for (raw in listOf(
            "jild 3 lai kr 5 tak",
            "jild 3 se lai kr 5 tak",
            "jild 3 lay kr 5 tak",
            "jild 3 se lay kr 5 tak",
            "jild 3 lai-kar 5 tak",
            "jild 3 ley-kr 5 tak",
            "jild 3 se lai-kar 5 tak",
            "jild 3 se ley-kr 5 tak"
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
            "hissa awwal lai kr soum tak",
            "hissa awwal se lai kr soum tak",
            "hissa awwal lay kr soum tak",
            "hissa awwal lai-kar soum tak",
            "hissa awwal ley-kr soum tak"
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
                "jild 3 lai kr aaya"
            )
        )
        for (sep in listOf("<", ">", "`")) {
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
            assertEquals(
                raw, setOf(1, 3),
                ordinalPairBookVolumeNumbers(
                    "hissa awwal${sep}soum"
                )
            )
            assertEquals(
                raw,
                books().bookDedupKey(
                    BookEntry(
                        title = "Bahar part first/third"
                    )
                ),
                books().bookDedupKey(
                    BookEntry(
                        title = "Bahar hissa awwal${sep}soum"
                    )
                )
            )
        }
        assertEquals(
            setOf(3, 4, 5),
            combinedBookVolumeNumbers("jild 3~5")
        )
        assertTrue(
            combinedBookVolumeNumbers("jild 3,4")
                .isEmpty()
        )
    }
}
