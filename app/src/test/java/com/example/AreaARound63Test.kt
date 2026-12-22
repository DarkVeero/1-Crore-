package com.example

import com.example.badges.MilestoneBadgeManager
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.GlobalStatsCache
import com.example.data.local.DailyCountEntity
import com.example.groups.GroupLogic
import com.example.qa.parseAiEnabled
import com.example.qa.parseConfigLanguages
import com.example.ui.screens.buildHistoryListItems
import com.example.ui.screens.groupHistoryDays
import com.example.ui.screens.normalizeYearsInputOrNull
import com.example.ui.screens.weekRangeLabel
import com.example.update.DriveVersionJsonUpdateSource
import com.google.firebase.Timestamp
import com.google.firebase.firestore.FieldValue
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth
import java.util.Date
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 63 Area A regression tests (written, not
// run here — Gradle is blocked in this cell).
// Triage C: org.json / SettingsScreen clinit need Android shadows.
@RunWith(RobolectricTestRunner::class)
class AreaARound63Test {

    // F1: global updated first bounded-valid;
    // totalUsers / updated_at /
    // announcedMilestones / sent_milestone.
    @Test
    fun globalUpdatedBoundedValidAliases() {
        val fetchedAt = 1_767_225_600_000L
        // Ancient canonical does not shadow a
        // good updated_at.
        val ancient = GlobalStatsCache
            .parseGlobalStatsDocument(
                true,
                mapOf(
                    "totalCount" to 10L,
                    "totalUsers" to 42L,
                    "updatedAtMillis" to 1L,
                    "updated_at" to fetchedAt,
                    "announcedMilestones" to
                        listOf(50_000L)
                ),
                fetchedAt
            )
        assertEquals(42L, ancient?.userCount)
        assertEquals(
            fetchedAt, ancient?.serverUpdatedAtMillis
        )
        assertEquals(
            listOf(50_000L), ancient?.sentMilestones
        )
        // Far-future canonical likewise.
        val future = GlobalStatsCache
            .parseGlobalStatsDocument(
                true,
                mapOf(
                    "totalCount" to 10L,
                    "userCount" to 3L,
                    "updatedAtMillis" to Long.MAX_VALUE,
                    "updated-at" to fetchedAt,
                    "sent_milestone" to
                        mapOf("100000" to true)
                ),
                fetchedAt
            )
        assertEquals(
            fetchedAt, future?.serverUpdatedAtMillis
        )
        assertEquals(
            listOf(100_000L), future?.sentMilestones
        )
        // Guard: a bounded canonical still wins.
        val canonical = GlobalStatsCache
            .parseGlobalStatsDocument(
                true,
                mapOf(
                    "totalCount" to 10L,
                    "userCount" to 3L,
                    "totalUsers" to 99L,
                    "updatedAtMillis" to fetchedAt,
                    "updated_at" to fetchedAt - 1_000L
                ),
                fetchedAt
            )
        assertEquals(3L, canonical?.userCount)
        assertEquals(
            fetchedAt, canonical?.serverUpdatedAtMillis
        )
    }

    // F2: deletedAt ancient/future heal.
    @Test
    fun deletedAtAncientFutureHeal() {
        val now = 1_767_225_600_000L
        fun profile(
            deleted: Boolean?,
            deletedAt: Long?
        ): Map<String, Any?> = buildMap {
            put("userId", "u1")
            put("displayName", "Ali")
            put("dailyTarget", 2600L)
            put("setupCompleted", true)
            put("reminder1Hour", 18L)
            put("reminder1Minute", 0L)
            put("reminder2Hour", 21L)
            put("reminder2Minute", 0L)
            put("remindersEnabled", true)
            if (deleted != null) put("deleted", deleted)
            if (deletedAt != null) {
                put("deletedAtMillis", deletedAt)
            }
            put("createdAt", Timestamp(Date(now)))
            put("updatedAt", Timestamp(Date(now)))
        }
        // Tombstone + ancient stamp heals to
        // 0 (unknown), deletion kept.
        var fields = DuroodRepository
            .cloudProfileRepairFields(
                profile(true, 1L), "u1", now
            )
        assertEquals(0L, fields["deletedAtMillis"])
        assertFalse(fields.containsKey("deleted"))
        // Tombstone + future stamp caps at
        // now + 7d.
        fields = DuroodRepository
            .cloudProfileRepairFields(
                profile(true, Long.MAX_VALUE), "u1", now
            )
        assertEquals(
            now + 7L * 24L * 60L * 60L * 1000L,
            fields["deletedAtMillis"]
        )
        // No tombstone: poison field deletes.
        fields = DuroodRepository
            .cloudProfileRepairFields(
                profile(false, 12_345L), "u1", now
            )
        assertTrue(
            fields["deletedAtMillis"] is FieldValue
        )
        fields = DuroodRepository
            .cloudProfileRepairFields(
                profile(null, Long.MAX_VALUE), "u1", now
            )
        assertTrue(
            fields["deletedAtMillis"] is FieldValue
        )
        // Guards: legit / 0 / absent stamps
        // repair nothing.
        for (stamp in listOf(now, 946_684_800_000L, 0L)) {
            fields = DuroodRepository
                .cloudProfileRepairFields(
                    profile(true, stamp), "u1", now
                )
            assertFalse(
                stamp.toString(),
                fields.containsKey("deletedAtMillis")
            )
        }
        fields = DuroodRepository
            .cloudProfileRepairFields(
                profile(null, null), "u1", now
            )
        assertFalse(
            fields.containsKey("deletedAtMillis")
        )
    }

    // F3: milestone span padding / Cf / Mn /
    // tag / fullwidth + the new false words.
    @Test
    fun milestoneSpanAndFalseWords() {
        for (falseForm in listOf(
            "never posted", "never_posted",
            "never-posted", "not delivered",
            "not_delivered", "not-delivered",
            "not yet sent", "not_yet_sent",
            "not-yet-sent", "in progress",
            "in_progress", "in-progress",
            "scheduled", "processing",
            "delivery failed", "delivery_failed",
            "delivery-failed", "returned",
            "refused", "superseded", "wiped",
            // Span padding: NBSP / em / ogham /
            // ideographic / Cf / Mn / tag.
            "\u00A0false\u00A0",
            "\u2003not sent\u2003",
            "\u1680false\u1680",
            "\u3000false\u3000",
            "\u200Bfalse\u200B",
            "\u0301false",
            "\uDB40\uDC61false\uDB40\uDC61",
            // Internal Cf / Mn / tag.
            "fal\u200Bse", "fal\u0301se",
            "not\uDB40\uDC61 sent",
            // Fullwidth spelling.
            "\uFF46\uFF41\uFF4C\uFF53\uFF45",
            "\uFF4E\uFF4F\uFF54\uFF3F" +
                "\uFF53\uFF45\uFF4E\uFF54"
        )) {
            assertTrue(
                falseForm,
                GlobalStatsCache
                    .isExplicitFalseMilestoneValue(
                        falseForm
                    )
            )
        }
        for (sentForm in listOf(
            "true", "sent", "posted", "delivered",
            "progress", "delivery", "return",
            "1", "1767225600000"
        )) {
            assertFalse(
                sentForm,
                GlobalStatsCache
                    .isExplicitFalseMilestoneValue(
                        sentForm
                    )
            )
        }
    }

    // F4: badge padding / colon twins / entry
    // separators / duplicate earliest.
    @Test
    fun badgeSeparatorsColonsDuplicate() {
        val now = 1_767_225_600_000L
        for (sep in listOf(
            "\u30FB", "\uFF65", "\u3001", "\u2027",
            "\u2219", "\u22C5", "\u2043"
        )) {
            assertEquals(
                sep,
                mapOf(1 to now, 2 to now),
                MilestoneBadgeManager.parseTimestamps(
                    "1:$now${sep}2:$now",
                    nowMillis = now
                )
            )
        }
        for (colon in listOf(
            "\uFE13", "\u02D0", "\uA789", "\u05C3"
        )) {
            assertEquals(
                colon,
                mapOf(1 to now, 2 to now),
                MilestoneBadgeManager.parseTimestamps(
                    "1${colon}$now;2${colon}$now",
                    nowMillis = now
                )
            )
        }
        // NBSP / tab / em padding around parts.
        for (pad in listOf("\u00A0", "\t", "\u2003")) {
            assertEquals(
                pad,
                mapOf(1 to now, 2 to now),
                MilestoneBadgeManager.parseTimestamps(
                    "${pad}1${pad}:${pad}$now${pad};" +
                        "${pad}2:$now$pad",
                    nowMillis = now
                )
            )
        }
        // Duplicate tier keeps the earliest.
        assertEquals(
            mapOf(1 to now - 1_000L),
            MilestoneBadgeManager.parseTimestamps(
                "1:$now;1:${now - 1_000L}",
                nowMillis = now
            )
        )
        assertEquals(
            mapOf(1 to now - 1_000L),
            MilestoneBadgeManager.parseTimestamps(
                "1:${now - 1_000L};1:$now",
                nowMillis = now
            )
        )
        // Guard: grouped millis preserved,
        // decimal rejects.
        assertEquals(
            mapOf(1 to now),
            MilestoneBadgeManager.parseTimestamps(
                "1:1,767,225,600,000",
                nowMillis = now
            )
        )
        assertEquals(
            emptyMap<Int, Long>(),
            MilestoneBadgeManager.parseTimestamps(
                "1:1,5", nowMillis = now
            )
        )
    }

    // F5: unicode padding boundedTrimmed
    // (backup date / id / tag / integer) +
    // grouping separators.
    @Test
    fun unicodePaddingAndGrouping() {
        for (pad in listOf("\u00A0", "\u202F", "\u3000")) {
            assertEquals(
                pad, "2026-12-01",
                BackupCodec.boundedTrimmedSpan(
                    "${pad}2026-12-01$pad", 10
                )
            )
            assertEquals(
                pad, "abc-1",
                BackupCodec.boundedTrimmedSpan(
                    "${pad}abc-1$pad", 128
                )
            )
            assertEquals(
                pad, "1 Crore",
                BackupCodec.boundedTrimmedSpan(
                    "${pad}1 Crore$pad", 32
                )
            )
            assertEquals(
                pad, "1000",
                GroupLogic.integerInputOrNull(
                    "${pad}1,000$pad", 12
                )
            )
        }
        // Backup decode: padded app tag, date
        // and counter id restore.
        val decoded = BackupCodec.decode(
            "{\"app\":\"\u00A01 Crore\u00A0\"," +
                "\"dailyCounts\":[{\"dateKey\":" +
                "\"\u00A02026-12-01\u00A0\"," +
                "\"count\":5}]," +
                "\"customCounters\":[{\"id\":" +
                "\"\u3000c1\u3000\",\"name\":\"Sub\"," +
                "\"targetCount\":10," +
                "\"currentCount\":3}]}"
        )
        assertEquals(
            listOf("2026-12-01" to 5L), decoded.days
        )
        assertEquals(
            "c1", decoded.customCounters.single().id
        )
        // Grouping separators.
        fun bounded(raw: String) =
            BackupCodec.boundedLong(
                JSONObject().put("count", raw),
                "count", 0L..100_000_000L
            )
        for (sep in listOf(
            "\u02BC", "\u2018", "\uFF3F", "\u2032",
            "\u02B9"
        )) {
            assertEquals(
                sep, 1_000L, bounded("1${sep}000")
            )
            assertEquals(
                sep, "1000",
                GroupLogic.integerInputOrNull(
                    "1${sep}000", 12
                )
            )
            // Decimal-shape guard.
            assertNull(sep, bounded("1${sep}5"))
        }
    }

    // F6: years refuse class.
    @Test
    fun yearsRefuseClass() {
        for (bad in listOf(
            "1^2", "1\uFF3E2", "1|2", "1\uFF5C2",
            "1<2", "1\uFF1C2", "1>2", "1\uFF1E2",
            "1&2", "1\uFF062",
            "1\u2082", "\u2081\u2082",
            "\u2460", "1\u2461", "\u2776",
            "\u2160", "1\u217B", "\u2189",
            "50\u2030", "50\u2031", "50\uFE6A",
            "1\u00A62", "1\u20162", "1\uFE332",
            "1\uFE542", "1\u20322", "1\u20332",
            "1\u20572", "2\u22C53", "2\u22193",
            "2\u2A2F3", "1\u29F82", "1\u29F52",
            "1\u25712"
        )) {
            assertNull(bad, normalizeYearsInputOrNull(bad))
        }
        // Guards unchanged.
        assertEquals(
            "1.5", normalizeYearsInputOrNull("1,5")
        )
        assertEquals(
            "10.54", normalizeYearsInputOrNull("10.54")
        )
        assertEquals("", normalizeYearsInputOrNull(""))
    }

    // F7: name tag plane / prev combining /
    // supplementary boundary.
    @Test
    fun nameTagPrevBoundary() {
        for (tag in listOf(
            "\uDB40\uDC00", // U+E0000
            "\uDB40\uDC61", // U+E0061
            "\uDB40\uDFFF" // U+E0FFF
        )) {
            assertEquals(
                "Ali Rza",
                boundedCleanedNameOrNull(
                    "Ali${tag}Rza"
                )
            )
            assertEquals(
                "Ali",
                boundedCleanedNameOrNull(
                    "${tag}Ali$tag"
                )
            )
        }
        // Previous base carrying airaab.
        assertEquals(
            "Ali\u064B Rza",
            stripInvisibleNameChars(
                "Ali\u064B\u034FRza"
            )
        )
        // Previous supplementary letter.
        assertEquals(
            "\uD835\uDC00 Rza",
            stripInvisibleNameChars(
                "\uD835\uDC00\u034FRza"
            )
        )
        // Guards: ZWNJ / airaab ride verbatim,
        // tag-only name is blank.
        val zwnj =
            "\u0639\u0644\u06CC\u200C\u0631\u0636\u0627"
        assertEquals(zwnj, boundedCleanedNameOrNull(zwnj))
        val airaab =
            "\u0645\u064F\u062D\u064E\u0645\u064E\u0651\u062F"
        assertEquals(
            airaab, boundedCleanedNameOrNull(airaab)
        )
        assertNull(
            boundedCleanedNameOrNull("\uDB40\uDC61")
        )
    }

    // F8: QaConfig ai keys, language keys
    // and separators.
    @Test
    fun qaConfigAiAndLanguages() {
        for (key in listOf(
            "isAIEnabled", "isGeminiEnabled",
            "is_gemini_enabled", "geminiToggle",
            "gemini_toggle", "ai_enable",
            "ai-enable", "geminiAllowed",
            "gemini_allowed", "AiEnabled"
        )) {
            assertFalse(
                key, parseAiEnabled(mapOf(key to false))
            )
            assertTrue(
                key, parseAiEnabled(mapOf(key to true))
            )
            assertFalse(
                key, parseAiEnabled(mapOf(key to "false"))
            )
        }
        assertTrue(
            parseAiEnabled(
                mapOf(
                    "aiEnabled" to true,
                    "isAIEnabled" to false
                )
            )
        )
        for (key in listOf(
            "displayLanguages", "display_languages",
            "display-languages",
            "interfaceLanguages",
            "interface_languages", "appLanguages",
            "app_languages", "selectedLanguages",
            "selected_languages", "selectedLocales",
            "selected_locales", "language-codes",
            "available-languages", "enabled-languages"
        )) {
            assertEquals(
                key,
                listOf("ur", "en"),
                parseConfigLanguages(
                    mapOf(key to listOf("ur", "en"))
                )
            )
        }
        for (sep in listOf(
            "\uFF3E", "\uFF40", "\u2B05", "\u27A1",
            "\u21D0", "\u22C5", "\u2219", "\u00F7",
            "\u2215", "\u2044", "\u2236", "\u02F8",
            "\uFE13", "\uA789", "\u05C3", "\uFE55",
            "\uFE59", "\uFE5B", "\u3014", "\uFF62",
            "\u27E6"
        )) {
            assertEquals(
                sep,
                listOf("ur", "en"),
                parseConfigLanguages(
                    mapOf("languages" to "ur${sep}en")
                )
            )
        }
        // Guards: bare display/app/selected
        // ignored, roman-urdu one language.
        for (key in listOf("display", "app", "selected")) {
            assertEquals(
                key,
                listOf("ur", "en", "ar"),
                parseConfigLanguages(mapOf(key to true))
            )
        }
        assertEquals(
            listOf("ur"),
            parseConfigLanguages(
                mapOf("languages" to "roman-urdu")
            )
        )
    }

    // F9: update forced / fingerprint /
    // changelog / size / buildNumber /
    // bool coercion.
    @Test
    fun updateAliasesCoercionFingerprint() {
        val hex = "ab".repeat(32)
        fun parse(extra: String) =
            DriveVersionJsonUpdateSource
                .parseVersionJson(
                    "{\"versionCode\":200," +
                        "\"versionName\":\"2.0\"," +
                        "\"apkUrl\":" +
                        "\"https://example.com/a.apk\"" +
                        extra + "}"
                )
        for (key in listOf(
            "mandatory", "forceUpdate",
            "force_update", "isMandatory",
            "is_mandatory", "is_critical",
            "critical_update", "criticalUpdate"
        )) {
            assertEquals(
                key, true,
                parse(",\"$key\":true")?.isForced
            )
        }
        // Bool coercion forms.
        for (value in listOf(
            "1", "\"yes\"", "\"forced\"",
            "\"mandatory\"", "{\"value\":true}",
            "{\"enabled\":true}"
        )) {
            assertEquals(
                value, true,
                parse(",\"isForced\":$value")?.isForced
            )
        }
        for (value in listOf(
            "0", "\"no\"", "false",
            "{\"value\":false}", "2"
        )) {
            assertEquals(
                value, false,
                parse(",\"isForced\":$value")?.isForced
            )
        }
        // Fingerprint separators / 8-group /
        // fullwidth / keys.
        val pairs = List(32) { "ab" }
        for (sep in listOf(
            "_", ".", "\u00A0", "\t", "\uFF1A"
        )) {
            assertEquals(
                sep, hex,
                parse(
                    ",\"fingerprint\":\"" +
                        pairs.joinToString(sep) + "\""
                )?.sha256
            )
        }
        assertEquals(
            hex,
            parse(
                ",\"apk-sha-256\":\"" +
                    List(8) { "abababab" }
                        .joinToString("_") + "\""
            )?.sha256
        )
        assertEquals(
            hex,
            parse(
                ",\"certificateSha256\":\"" +
                    List(8) { "abababab" }
                        .joinToString(".") + "\""
            )?.sha256
        )
        // Fullwidth hex.
        val fullwidth = hex.map { ch ->
            if (ch in 'a'..'f') {
                '\uFF41' + (ch - 'a')
            } else {
                ch
            }
        }.joinToString("")
        assertEquals(
            hex,
            parse(",\"sha256\":\"$fullwidth\"")?.sha256
        )
        // Changelog / size / buildNumber.
        for (key in listOf(
            "whatsNew", "whats_new", "changeLog",
            "change_log", "notes"
        )) {
            assertEquals(
                key, "Notes here",
                parse(",\"$key\":\"Notes here\"")
                    ?.changelog
            )
        }
        for (key in listOf(
            "apkSize", "apk_size", "fileSizeBytes",
            "file_size_bytes"
        )) {
            assertEquals(
                key, 123_456L,
                parse(",\"$key\":123456")?.sizeBytes
            )
        }
        val build = DriveVersionJsonUpdateSource
            .parseVersionJson(
                "{\"buildNumber\":201," +
                    "\"versionName\":\"2.1\"," +
                    "\"apkUrl\":" +
                    "\"https://example.com/b.apk\"}"
            )
        assertEquals(201, build?.versionCode)
        // Guard: malformed fingerprint drops.
        assertNull(
            parse(",\"sha256\":\"ab_cd-ef\"")?.sha256
        )
    }

    // F10: history stats window / totals /
    // week label guard.
    @Test
    fun historyWindowTotalsWeekLabel() {
        val today = LocalDate.of(2026, 12, 16)
        val real = DailyCountEntity(
            "u1", "2026-12-01", 5L
        )
        val future = DailyCountEntity(
            "u1", "2999-01-01", 100_000_000L
        )
        val ancient = DailyCountEntity(
            "u1", "0001-01-01", 100_000_000L
        )
        val (months, ungrouped) = groupHistoryDays(
            listOf(real, future, ancient), today
        )
        assertEquals(
            setOf(YearMonth.of(2026, 12)), months.keys
        )
        assertEquals(listOf(future, ancient), ungrouped)
        val items = buildHistoryListItems(
            monthsMap = months,
            ungroupedDays = ungrouped,
            expandedYears = emptySet(),
            expandedMonths = setOf(
                YearMonth.of(2026, 12)
            ),
            expandedWeeks = emptySet(),
            currentYear = 2026
        )
        val monthTotal = items.filterIsInstance<
            com.example.ui.screens.HistoryListItem
                .MonthHeader
        >().single().total
        assertEquals(5L, monthTotal)
        // Week label guard.
        val ym = YearMonth.of(2026, 12)
        assertEquals("1–7 Dec", weekRangeLabel(ym, 0))
        assertEquals("1–7 Dec", weekRangeLabel(ym, -3))
        assertEquals("29–31 Dec", weekRangeLabel(ym, 6))
        assertEquals("29–31 Dec", weekRangeLabel(ym, 5))
        assertEquals("8–14 Dec", weekRangeLabel(ym, 2))
    }

    // F11: backup zero/negative skipped +
    // verify null dailyCounts gate.
    @Test
    fun backupSkippedAndVerifyGate() {
        // Encode: negative ledger day counted
        // skipped, zero uncounted.
        val outcome = BackupCodec.encodeWithOutcome(
            profile = null,
            days = emptyList(),
            groupDailyLedger = mapOf(
                "g1" to mapOf(
                    "2026-12-01" to -5L,
                    "2026-12-02" to 0L,
                    "2026-12-03" to 7L
                )
            )
        )
        assertEquals(1, outcome.skippedInvalidLedgerDays)
        assertEquals(1, outcome.skippedInvalidTotal)
        // Decode: zero skipped uncounted,
        // negative dropped+counted.
        val decoded = BackupCodec.decode(
            "{\"dailyCounts\":[]," +
                "\"groupDailyLedger\":{\"g1\":{" +
                "\"2026-12-01\":-5," +
                "\"2026-12-02\":0," +
                "\"2026-12-03\":7}}}"
        )
        assertEquals(1, decoded.droppedLedgerDays)
        assertEquals(
            mapOf("g1" to mapOf("2026-12-03" to 7L)),
            decoded.groupDailyLedger
        )
        // Verify gate: null dailyCounts fails,
        // null-only sections fail, legit and
        // empty-array backups pass.
        assertTrue(
            BackupCodec.verifyBackupRoundTrip(
                "{\"dailyCounts\":null}"
            ).isFailure
        )
        assertTrue(
            BackupCodec.verifyBackupRoundTrip(
                "{\"app\":\"1 Crore\"," +
                    "\"dailyCounts\":null}"
            ).isFailure
        )
        assertTrue(
            BackupCodec.verifyBackupRoundTrip(
                "{\"profile\":null}"
            ).isFailure
        )
        assertTrue(
            BackupCodec.verifyBackupRoundTrip(
                "{\"app\":\"1 Crore\"," +
                    "\"dailyCounts\":[]}"
            ).isSuccess
        )
        assertTrue(
            BackupCodec.verifyBackupRoundTrip(
                outcome.json
            ).isSuccess
        )
    }
}
