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

// Round 61 Area C regression tests (written, not
// run here — Gradle is blocked in this cell).
@RunWith(RobolectricTestRunner::class)
class AreaCRound61Test {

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

    // F1: a leading : / = / => poisons the
    // parent whole; legit and truncated
    // scans stay as before.
    @Test
    fun arrayLeadingColonEqualsPoison() {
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
            ":{\"timestamps\":[$now]}",
            "={\"timestamps\":[$now]}",
            "=>{\"timestamps\":[$now]}",
            " : {\"timestamps\":[$now]}",
            "= [{\"timestamps\":[$now]}]"
        )) {
            assertEquals(raw, 0L, arrayStamp(raw))
        }
        assertEquals(
            now,
            arrayStamp("{\"timestamps\":[$now]}")
        )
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

    // F2: U+201B / U+201F / U+301F parity —
    // linkify stop, validator reject, hawala
    // wrap, ordinal dedup.
    @Test
    fun bracketLinkifyValidatorParity() {
        for (mark in listOf(
            "\u201B", "\u201F", "\u301F"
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
            "\u201B" to "\u2019",
            "\u201F" to "\u201D",
            "\u301D" to "\u301F"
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
    // forms, form keys, 3000/FF65/00B7 and
    // dash-family separators.
    // deactivate untouched (owner).
    @Test
    fun fcmForms() {
        for (sep in listOf(
            "\u3000", "\uFF65", "\u00B7",
            "\u2010", "\u2011", "\u2012",
            "\u2013", "\u2014", "\u2015"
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
            "command_type", "commandType",
            "op_type", "opType",
            "payload_type", "payloadType"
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
            "annihilate" to "annihilated",
            "demolish" to "demolished",
            "raze" to "razed",
            "efface" to "effaced"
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
            "hibernate" to "hibernated",
            "cease" to "ceased"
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
            "inactive", "announcement_inactive",
            "inactive_announcement"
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
            "reload_all", "pull_updates",
            "get_updates", "hard_refresh"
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
            "dailyQuota", "quotaPerDay",
            "capPerDay", "displaysPerDay",
            "impressionsDaily", "viewsDaily",
            "daily_quota", "quota_per_day",
            "cap_per_day", "displays_per_day",
            "impressions_daily", "views_daily",
            "daily-quota", "quota-per-day",
            "cap-per-day", "displays-per-day",
            "impressions-daily", "views-daily"
        )) {
            assertEquals(
                key, 2,
                parse(mapOf(key to 2))?.maxShowsPerDay
            )
        }
        for (key in listOf(
            "weeklyQuota", "quotaPerWeek",
            "capPerWeek", "displaysPerWeek",
            "impressionsWeekly", "viewsWeekly",
            "weekly_quota", "quota_per_week",
            "cap_per_week", "displays_per_week",
            "impressions_weekly", "views_weekly",
            "weekly-quota", "quota-per-week",
            "cap-per-week", "displays-per-week",
            "impressions-weekly", "views-weekly"
        )) {
            assertEquals(
                key, 9,
                parse(mapOf(key to 9))?.maxShowsPerWeek
            )
        }
        for (key in listOf(
            "onceOnly", "onlyOnce",
            "oneTimeOnly", "singleDisplay",
            "once_only", "only_once",
            "one_time_only", "single_display",
            "once-only", "only-once",
            "one-time-only", "single-display"
        )) {
            assertTrue(
                key,
                parse(mapOf(key to true))?.showOnce ==
                    true
            )
        }
        for (key in listOf(
            "isCritical", "priorityHigh",
            "topPriority", "is_critical",
            "priority_high", "top_priority",
            "is-critical", "priority-high",
            "top-priority"
        )) {
            assertTrue(
                key,
                parse(mapOf(key to true))?.isUrgent ==
                    true
            )
        }
        for (key in listOf(
            "inactiveThreshold",
            "daysSinceLastSeen", "idleDays",
            "daysIdle", "absentDays",
            "inactive_threshold",
            "days_since_last_seen",
            "idle_days", "days_idle",
            "absent_days",
            "inactive-threshold",
            "days-since-last-seen",
            "idle-days", "days-idle",
            "absent-days"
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
                    "\"dailyQuota\":2," +
                    "\"weeklyQuota\":9," +
                    "\"isCritical\":true," +
                    "\"onceOnly\":true," +
                    "\"inactiveThreshold\":7}"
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
            "dailyQuota", "views_daily",
            "impressions-weekly",
            "onceOnly", "single_display",
            "isCritical", "top-priority",
            "inactiveThreshold",
            "days_since_last_seen"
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
        for (mark in listOf("\u2214", "\u2A22")) {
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
        for (mark in listOf("\u2A2A")) {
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
        for (mark in listOf("\u0701", "\u0702")) {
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
        for (mark in listOf("\u24BA")) {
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
                    title = "Bahar jild 2\u24BA1"
                )
            )
        )
    }

    // F6: manifest aliases, twins,
    // first-present-wins.
    @Test
    fun manifestAliases() {
        val sha = "a".repeat(64)
        val alias = LocalDataSync.parseManifest(
            "{\"releaseNumber\":12,\"files\":{" +
                "\"starter\":{" +
                "\"directUrl\":" +
                "\"https://example.com/s.json\"," +
                "\"fileSizeBytes\":100," +
                "\"sha256Checksum\":\"$sha\"," +
                "\"entries\":{\"qa\":1," +
                "\"notes\":2,\"books\":3}}}}"
        )
        assertEquals(12, alias?.version)
        assertEquals(100, alias?.starter?.bytes)
        assertEquals(sha, alias?.starter?.sha256)
        val alias2 = LocalDataSync.parseManifest(
            "{\"manifest_number\":13,\"files\":{" +
                "\"starter\":{" +
                "\"direct_url\":" +
                "\"https://example.com/s.json\"," +
                "\"totalSize\":200," +
                "\"contentHash\":\"$sha\"," +
                "\"revisionNumber\":13," +
                "\"entries\":{\"qa\":1," +
                "\"notes\":2,\"books\":3}}}}"
        )
        assertEquals(13, alias2?.version)
        assertEquals(200, alias2?.starter?.bytes)
        assertEquals(13, alias2?.starter?.version)
        val alias3 = LocalDataSync.parseManifest(
            "{\"contentVersion\":14,\"files\":{" +
                "\"starter\":{" +
                "\"direct-url\":" +
                "\"https://example.com/s.json\"," +
                "\"payloadSize\":300," +
                "\"content_hash\":\"$sha\"," +
                "\"entries\":{\"qa\":1," +
                "\"notes\":2,\"books\":3}}}}"
        )
        assertEquals(14, alias3?.version)
        assertEquals(300, alias3?.starter?.bytes)
        val alias4 = LocalDataSync.parseManifest(
            "{\"packageVersion\":15,\"files\":{" +
                "\"starter\":{" +
                "\"url\":\"https://example.com/s.json\"," +
                "\"octetLength\":400," +
                "\"sha256_checksum\":\"$sha\"," +
                "\"entries\":{\"qa\":1," +
                "\"notes\":2,\"books\":3}}}}"
        )
        assertEquals(15, alias4?.version)
        assertEquals(400, alias4?.starter?.bytes)
        // First present wins.
        assertNull(
            LocalDataSync.parseManifest(
                "{\"version\":0," +
                    "\"releaseNumber\":12," +
                    "\"files\":{}}"
            )
        )
        val badBytes = LocalDataSync.parseManifest(
            "{\"version\":12,\"files\":{" +
                "\"starter\":{" +
                "\"url\":\"https://example.com/s.json\"," +
                "\"bytes\":0,\"fileSizeBytes\":100," +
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

    // F7: created aliases, nested nanos;
    // active keys/inverse/status/strings.
    @Test
    fun createdAtAndActiveFlag() {
        val seconds = 1_767_225_600L
        val millis = seconds * 1000L
        fun created(json: String): Long =
            LocalDataSync.parseCreatedAtMillis(
                JSONObject(json)
            )
        for (key in listOf(
            "submittedAt", "originatedAt",
            "timeCreated", "submitted_at",
            "originated_at", "time_created"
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
            "epoch_nanos", "timestamp_nanos",
            "unix_nanos", "epochNanos",
            "timestampNanos", "unixNanos"
        )) {
            assertEquals(
                key, millis,
                created(
                    "{\"createdAt\":{\"$key\":" +
                        "${millis * 1_000_000L}}}"
                )
            )
        }

        fun active(json: String): Boolean =
            LocalDataSync.parseActiveFlag(
                JSONObject(json)
            )
        for (status in listOf(
            "in_service", "in_effect",
            "serving", "healthy", "nominal"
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
            "isAvailable", "isLive", "is_open",
            "is_available", "is_live", "isOpen"
        )) {
            assertFalse(
                key, active("{\"$key\":false}")
            )
            assertTrue(
                key, active("{\"$key\":true}")
            )
        }
        for (key in listOf(
            "isArchived", "isExpired",
            "isRevoked", "isSuspended",
            "isPaused", "is_archived",
            "is_expired", "is_revoked",
            "is_suspended", "is_paused"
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

    // F8: Gemini comment masking, keys,
    // string separators.
    @Test
    fun geminiCommentsKeysSeparators() {
        for (raw in listOf(
            "=begin\n[\"shell\"]\n=end\n[\"item_1\"]",
            "#= [\"shell\"] =# [\"item_1\"]",
            "<# [\"shell\"] #> [\"item_1\"]",
            "{{!-- [\"shell\"] --}} [\"item_1\"]",
            "#[[ [\"shell\"] ]] [\"item_1\"]",
            "[\"item_1\" #=] =#]",
            "[\"item_1\" <#] #>]",
            "[\"item_1\" {{!--] --}}]",
            "[\"item_1\" #[[ ] ]] ]"
        )) {
            assertEquals(
                raw, listOf("item_1"),
                GeminiBookSuggest.parseTitles(raw)
            )
        }
        // String content is never masked.
        for (raw in listOf(
            "a#=b", "a<#b", "a{{!--b", "a#[[b"
        )) {
            assertEquals(
                raw, listOf(raw),
                GeminiBookSuggest.parseTitles(
                    "[\"$raw\"]"
                )
            )
        }
        for (key in listOf(
            "queryKeywords", "concepts",
            "query_keywords"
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
            "titleIds", "chosenTitles",
            "hitIds", "title_ids",
            "chosen_titles", "hit_ids"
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
                    "\"titleIds\":[\"...\"]," +
                    "\"hitIds\":[\"item_1\"]}",
                setOf("item_1")
            ).ids
        )
        for (sep in listOf(
            "!", "?", "$", "%", "@", "#", "="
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

    // F9: chautha/panchwa/chhata/satwa/
    // aathwa darja, Urdu kin, aik,
    // year(3) / year[3] / year<3>.
    @Test
    fun darjaForms() {
        for ((raw, expected) in listOf(
            "chautha darja" to "خاصہ دوم",
            "panchwa darja" to "عالیہ اول",
            "chhata darja" to "عالیہ دوم",
            "satwa darja" to "عالمیہ اول",
            "aathwa darja" to "عالمیہ دوم",
            "چوتھا درجہ" to "خاصہ دوم",
            "پانچواں درجہ" to "عالیہ اول",
            "چھٹا درجہ" to "عالیہ دوم",
            "ساتواں درجہ" to "عالمیہ اول",
            "آٹھواں درجہ" to "عالمیہ دوم",
            "year aik" to "عامہ اول",
            "darja aik" to "عامہ اول",
            "saal aik" to "عامہ اول",
            "year(3)" to "خاصہ اول",
            "year[3]" to "خاصہ اول",
            "year<3>" to "خاصہ اول",
            "darja(3)" to "خاصہ اول",
            "saal[3]" to "خاصہ اول",
            "درجہ(۳)" to "خاصہ اول",
            "سال<۳>" to "خاصہ اول"
        )) {
            assertEquals(
                raw, expected, books().parseDarja(raw)
            )
        }
        for (word in listOf(
            "chautha", "panchwa", "chhata",
            "satwa", "aathwa"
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
        assertTrue(
            books().parseSmartFilters(
                "aik saal ki kitab", null
            ).bookTokens.none {
                it == "aik" || it == "saal"
            }
        )
        assertNull(books().parseDarja("year(9)"))
        assertNull(books().parseDarja("year(2023)"))
    }

    // F10: audience and type synonyms,
    // BOOK_WORDS parity, DAO parity.
    // khawateen/men/women and bare
    // kitaab stay out (owner).
    @Test
    fun audienceAndType() = runBlocking {
        for (word in listOf(
            "بچے", "بچوں", "bachay", "bachche"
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
        for (word in listOf("bachiyan")) {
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
            listOf("bachiyan", "بچوں")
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
            "حواشی" to "sharh",
            "hawashi" to "sharh",
            "رسائل" to "book",
            "rasail" to "book",
            "مجموعات" to "book",
            "majmuaat" to "book"
        )) {
            assertEquals(
                raw, expected, canonicalBookType(raw)
            )
            assertEquals(
                raw, expected,
                LocalDataSync.canonicalImportType(raw)
            )
            assertTrue(raw, isBookRequest(raw))
        }
        for (raw in listOf("حواشی", "hawashi")) {
            assertEquals(
                raw,
                canonicalBookType(raw),
                books().requestedType(raw)
            )
        }
        // Bare book words ask no hard filter.
        assertNull(books().requestedType("rasail"))
        assertNull(books().requestedType("kitaab"))
        assertTrue(
            books().parseSmartFilters(
                "bahar rasail ke notes", null
            ).bookTokens.none { it == "rasail" }
        )
    }

    // F11: language prefix/spellings,
    // config keys, ai keys (OFF honoured,
    // canonical guard).
    @Test
    fun languageForms() {
        for ((raw, expected) in listOf(
            "taleemi zuban urdu" to "ur",
            "taleemi zuban roman urdu" to "ur",
            "engliss" to "en"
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
        assertEquals(
            "ps",
            LocalDataSync
                .canonicalImportLanguage("pakhtoo")
        )
        assertNull(
            canonicalConfigLanguage(
                "taleemi zuban urdu class"
            )
        )
        for (key in listOf(
            "allowedLanguages",
            "permittedLanguages",
            "enabledLocales",
            "permitted_languages",
            "enabled_locales"
        )) {
            assertEquals(
                key, listOf("ur"),
                parseQaConfigData(
                    mapOf(key to listOf("urdu"))
                ).languages
            )
        }
        for (key in listOf(
            "allowAi", "allowGemini",
            "useGemini", "aiFlag", "geminiFlag",
            "allow_ai", "allow_gemini",
            "ai_flag", "gemini_flag"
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
                    "allowAi" to false
                )
            ).aiEnabled
        )
    }

    // F12: hawala labels and separators.
    @Test
    fun hawalaLabelsSeparators() {
        for (raw in listOf(
            "Further references: کتاب",
            "Works consulted: کتاب",
            "Select bibliography: کتاب",
            "List of references: کتاب",
            "فہرست حوالہ جات: کتاب",
            "مآخذ: کتاب",
            "منابع: کتاب",
            "Further references number: کتاب",
            "List of references number: کتاب",
            "مآخذ رقم: کتاب",
            "منابع نمبر: کتاب",
            // Multi-word labels from earlier
            // rounds strip too (matchWord
            // space fix).
            "Works cited: کتاب",
            "Reference list: کتاب",
            "قائمة المصادر: کتاب"
        )) {
            assertEquals(
                raw, "کتاب",
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
        for (sep in listOf(
            "\u0701", "\u0702", "\u2030",
            "\u2031", "\u2032", "\u2033",
            "\u203C", "\u203D"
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
            "Further references book is here",
            "مآخذ کتاب",
            "منابع کتاب"
        )) {
            assertEquals(
                raw, raw,
                LocalDataSync.boundedHawalaReference(raw)
            )
        }
    }

    // F13: volume range spellings digit +
    // ordinal + dedup; ! ? $ % lists.
    // ASCII comma stays unsafe.
    @Test
    fun volumeRangeSpellingsAndLists() {
        for (raw in listOf(
            "jild 3 ley kr 5 tak",
            "jild 3 se ley kr 5 tak",
            "jild 3 lay-ker 5 tak",
            "jild 3 ley-ker 5 tak",
            "jild 3 lai kar 5 tak",
            "jild 3 se lai kar 5 tak"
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
            "hissa awwal ley kr soum tak",
            "hissa awwal se ley kr soum tak",
            "hissa awwal lay-ker soum tak",
            "hissa awwal ley-ker soum tak",
            "hissa awwal lai kar soum tak"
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
                "jild 3 ley kr aaya"
            )
        )
        for (sep in listOf("!", "?", "$", "%")) {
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
        assertTrue(
            combinedBookVolumeNumbers("jild 3,4")
                .isEmpty()
        )
    }
}
