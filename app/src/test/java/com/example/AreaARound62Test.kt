package com.example

import com.example.badges.MilestoneBadgeManager
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.GlobalStatsCache
import com.example.groups.GroupLogic
import com.example.qa.parseAiEnabled
import com.example.qa.parseConfigLanguages
import com.example.ui.screens.normalizeYearsInputOrNull
import com.example.update.DriveVersionJsonUpdateSource
import com.google.firebase.Timestamp
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

// Round 62 Area A regression tests (written, not
// run here — Gradle is blocked in this cell).
// Triage C: org.json / SettingsScreen clinit need Android shadows.
@RunWith(RobolectricTestRunner::class)
class AreaARound62Test {

    // F1: sync ancient floor repairs; 0 / absent
    // / floor legit.
    @Test
    fun syncAncientFloorRepair() {
        val now = 1_767_225_600_000L
        val floor = 946_684_800_000L
        for (ancient in listOf(0L, 1L, floor - 1L)) {
            assertTrue(
                ancient.toString(),
                DuroodRepository
                    .cloudTimestampNeedsRepair(
                        Timestamp(Date(ancient)), now
                    )
            )
        }
        assertFalse(
            DuroodRepository.cloudTimestampNeedsRepair(
                Timestamp(Date(floor)), now
            )
        )
        assertFalse(
            DuroodRepository.cloudTimestampNeedsRepair(
                Timestamp(Date(now)), now
            )
        )
        // Stamp twin: 1..pre-2000 heals to 0,
        // 0 (absent/unrecorded) and the floor
        // pass with no repair.
        for (ancient in listOf(1L, 12_345L, floor - 1L)) {
            assertEquals(
                ancient.toString(), 0L,
                DuroodRepository.cloudStampRepairValue(
                    ancient, now
                )
            )
        }
        assertNull(
            DuroodRepository.cloudStampRepairValue(0L, now)
        )
        assertNull(
            DuroodRepository.cloudStampRepairValue(
                floor, now
            )
        )
        assertNull(
            DuroodRepository.cloudStampRepairValue(
                now, now
            )
        )
        // Whole-doc: ancient client stamp +
        // createdAt repair; legit updatedAt and
        // an absent optional stamp stay out.
        val fields = DuroodRepository
            .cloudDayRepairFields(
                mapOf(
                    "userId" to "u1",
                    "dateKey" to "2026-01-01",
                    "count" to 5L,
                    "clientUpdatedAt" to 1L,
                    "createdAt" to Timestamp(Date(0L)),
                    "updatedAt" to Timestamp(Date(now))
                ),
                "u1", "2026-01-01", null, now
            )
        assertEquals(0L, fields["clientUpdatedAt"])
        assertTrue(fields.containsKey("createdAt"))
        assertFalse(fields.containsKey("updatedAt"))
        assertFalse(fields.containsKey("manualEditAtMillis"))
        // Guard: a legit doc repairs nothing.
        assertEquals(
            emptyMap<String, Any>(),
            DuroodRepository.cloudDayRepairFields(
                mapOf(
                    "userId" to "u1",
                    "dateKey" to "2026-01-01",
                    "count" to 5L,
                    "clientUpdatedAt" to 0L,
                    "createdAt" to Timestamp(Date(now)),
                    "updatedAt" to Timestamp(Date(now))
                ),
                "u1", "2026-01-01", null, now
            )
        )
    }

    // F2: global snake aliases first-valid.
    @Test
    fun globalSnakeAliases() {
        val fetchedAt = 1_767_225_600_000L
        val snake = GlobalStatsCache
            .parseGlobalStatsDocument(
                true,
                mapOf(
                    "total_count" to 123_456L,
                    "user_count" to 42L,
                    "updated_at_millis" to fetchedAt,
                    "sent_milestones" to
                        listOf(50_000L, 100_000L)
                ),
                fetchedAt
            )
        assertEquals(123_456L, snake?.totalCount)
        assertEquals(42L, snake?.userCount)
        assertEquals(
            fetchedAt, snake?.serverUpdatedAtMillis
        )
        assertEquals(
            listOf(50_000L, 100_000L),
            snake?.sentMilestones
        )
        // Malformed canonicals do not shadow
        // good snake twins.
        val shadowed = GlobalStatsCache
            .parseGlobalStatsDocument(
                true,
                mapOf(
                    "totalCount" to "junk",
                    "total_count" to 7L,
                    "userCount" to -1L,
                    "user_count" to 3L,
                    "updatedAtMillis" to "junk",
                    "updated_at_millis" to fetchedAt,
                    "sentMilestones" to "junk",
                    "sent_milestones" to
                        mapOf("50000" to true)
                ),
                fetchedAt
            )
        assertEquals(7L, shadowed?.totalCount)
        assertEquals(3L, shadowed?.userCount)
        assertEquals(
            fetchedAt, shadowed?.serverUpdatedAtMillis
        )
        assertEquals(
            listOf(50_000L), shadowed?.sentMilestones
        )
        // Guard: canonical wins when valid.
        val canonical = GlobalStatsCache
            .parseGlobalStatsDocument(
                true,
                mapOf(
                    "totalCount" to 9L,
                    "total_count" to 7L,
                    "userCount" to 2L,
                    "user_count" to 3L
                ),
                fetchedAt
            )
        assertEquals(9L, canonical?.totalCount)
        assertEquals(2L, canonical?.userCount)
    }

    // F3: milestone lakh grouping; western
    // multi guard.
    @Test
    fun milestoneLakhGrouping() {
        for ((text, expected) in listOf(
            "1,00,000" to listOf(100_000L),
            "10,00,000" to listOf(1_000_000L),
            "1,00,00,000" to listOf(10_000_000L),
            "1,00,000,10,00,000" to
                listOf(100_000L, 1_000_000L),
            "50,000,1,00,000" to
                listOf(50_000L, 100_000L),
            // Western guards unchanged.
            "50,000,100,000" to
                listOf(50_000L, 100_000L),
            "1,000,000" to listOf(1_000_000L),
            "100,200" to listOf(100_200L)
        )) {
            assertEquals(
                text, expected,
                GlobalStatsCache
                    .parseMilestoneCommaList(text)
            )
            assertEquals(
                text, expected,
                GlobalStatsCache.parseMilestoneList(
                    listOf(text)
                )
            )
            assertEquals(
                text, expected,
                GlobalStatsCache
                    .parseMilestoneScalar(text)
            )
        }
    }

    // F4: false unicode spaces, never__sent and
    // the remaining not-sent words.
    @Test
    fun milestoneFalseWordsAndSpaces() {
        for (falseForm in listOf(
            "aborted", "discarded", "erased",
            "purged", "unpublished", "not posted",
            "not_posted", "not-posted", "awaiting",
            "undelivered", "bounced",
            "never\u00A0sent", "never\u2003sent",
            "not\u2002posted", "never__sent",
            "not--sent", "\u00A0false\u00A0",
            "on\u3000hold"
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
            "published", "1", "1767225600000"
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

    // F5: years operators refuse whole.
    @Test
    fun yearsOperatorsRefuse() {
        for (bad in listOf(
            "1:30", "1\uFF1A30", "50%", "50\uFF05",
            "1;5", "1\uFF1B5", "1\u061B5",
            "1\\2", "1\uFF3C2", "1\u00F72",
            "2\u00D73", "2*3", "2\u27153",
            "1'5", "1\u20195", "1\uFF075",
            "\u00BD", "1\u00BD", "\u2153",
            "1\u00B2", "2\u00B3", "10\u2075"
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

    // F6: grouping em/ogham/fullwidth-apostrophe/
    // Arabic-comma/space separators.
    @Test
    fun groupingUnicodeSeparators() {
        fun bounded(raw: String) =
            BackupCodec.boundedLong(
                JSONObject().put("count", raw),
                "count", 0L..100_000_000L
            )
        for (sep in listOf(
            "\u2003", "\u1680", "\uFF07", "\u060C",
            "\u2002", "\u2007", "\u200A", "\u3000",
            "\u205F"
        )) {
            val grouped = "1${sep}000"
            assertEquals(sep, 1_000L, bounded(grouped))
            assertEquals(
                sep, 1_000L,
                DuroodRepository.salvageCloudLong(grouped)
            )
            assertEquals(
                sep, "1000",
                GroupLogic.integerInputOrNull(
                    grouped, 12
                )
            )
            // Decimal-comma guard: malformed
            // group sizes still reject.
            assertNull(sep, bounded("1${sep}5"))
            assertNull(
                sep,
                GroupLogic.integerInputOrNull(
                    "12${sep}34", 12
                )
            )
        }
        // Lakh shape through the new separators.
        assertEquals(
            100_000L, bounded("1\u200300\u2003000")
        )
    }

    // F7: badge fullwidth/Arabic comma, bullet,
    // space, ratio/small colon; grouped millis
    // preserved, decimal rejects.
    @Test
    fun badgeSeparatorsAndColons() {
        val now = 1_767_225_600_000L
        for (sep in listOf(
            "\uFF0C", "\u060C", "\u2022", "\u00B7",
            " "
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
        for (colon in listOf("\u2236", "\uFE55")) {
            assertEquals(
                colon,
                mapOf(1 to now, 2 to now),
                MilestoneBadgeManager.parseTimestamps(
                    "1${colon}$now;2${colon}$now",
                    nowMillis = now
                )
            )
        }
        // Grouped millis preserved beside the
        // new entry separators.
        assertEquals(
            mapOf(1 to now, 2 to now),
            MilestoneBadgeManager.parseTimestamps(
                "1:1\uFF0C767\uFF0C225\uFF0C600\uFF0C000" +
                    "\uFF0C2:$now",
                nowMillis = now
            )
        )
        assertEquals(
            mapOf(1 to now, 2 to now),
            MilestoneBadgeManager.parseTimestamps(
                "1:1 767 225 600 000 2:$now",
                nowMillis = now
            )
        )
        // Guard: decimal millis rejects.
        assertEquals(
            emptyMap<Int, Long>(),
            MilestoneBadgeManager.parseTimestamps(
                "1:1767225600000.5", nowMillis = now
            )
        )
        assertEquals(
            emptyMap<Int, Long>(),
            MilestoneBadgeManager.parseTimestamps(
                "1:1,5", nowMillis = now
            )
        )
    }

    // F8: name Mn/filler/lone-surrogate boundary;
    // ZWNJ/airaab guard.
    @Test
    fun nameBoundaryInvisibleClass() {
        for (invisible in listOf(
            "\u034F", "\uFE0F", "\u180B", "\u0610",
            "\uDB40\uDD00", "\u115F", "\uFFFC",
            "\uD800", "\uDC00"
        )) {
            assertEquals(
                "Ali Rza",
                boundedCleanedNameOrNull(
                    "Ali${invisible}Rza"
                )
            )
            assertEquals(
                "Ali Rza",
                stripInvisibleNameChars(
                    "Ali${invisible}Rza"
                )
            )
        }
        // Edge members strip with no padding;
        // a variation selector on an emoji
        // leaves the emoji plain.
        assertEquals(
            "Ali",
            boundedCleanedNameOrNull("\u034FAli\u0610")
        )
        assertEquals(
            "\u2764",
            boundedCleanedNameOrNull("\u2764\uFE0F")
        )
        assertNull(boundedCleanedNameOrNull("\u115F\uFFFC"))
        // Guards: internal ZWNJ and airaab ride
        // verbatim.
        val zwnj =
            "\u0639\u0644\u06CC\u200C\u0631\u0636\u0627"
        assertEquals(zwnj, boundedCleanedNameOrNull(zwnj))
        val airaab =
            "\u0645\u064F\u062D\u064E\u0645\u064E\u0651\u062F"
        assertEquals(
            airaab, boundedCleanedNameOrNull(airaab)
        )
    }

    // F9: QaConfig ai keys, language separators
    // and visible/picker/ui keys.
    @Test
    fun qaConfigAiAndLanguages() {
        for (key in listOf(
            "useAI", "isAiEnabled", "is_ai_enabled",
            "aiToggle", "ai_toggle", "AI", "Gemini",
            "allowAI", "gemini_switch",
            "geminiSwitch", "ai_allowed",
            "aiAllowed"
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
        // Canonical guard still wins.
        assertTrue(
            parseAiEnabled(
                mapOf(
                    "aiEnabled" to true,
                    "useAI" to false
                )
            )
        )
        for (sep in listOf(
            "\u2192", "\u2190", "\u21D2", "\u00D7",
            "\u2715", "\u00AB", "\u00BB", "\u2039",
            "\u2027"
        )) {
            assertEquals(
                sep,
                listOf("ur", "en"),
                parseConfigLanguages(
                    mapOf("languages" to "ur${sep}en")
                )
            )
        }
        assertEquals(
            listOf("ur", "en"),
            parseConfigLanguages(
                mapOf(
                    "languages" to
                        "\uFF3Bur\uFF3D\uFF3Ben\uFF3D"
                )
            )
        )
        for (key in listOf(
            "visibleLanguages", "visible_languages",
            "pickerLanguages", "picker_languages",
            "uiLanguages", "ui_languages",
            "ui-languages"
        )) {
            assertEquals(
                key,
                listOf("ur", "en"),
                parseConfigLanguages(
                    mapOf(key to listOf("ur", "en"))
                )
            )
            assertEquals(
                key,
                listOf("ur"),
                parseConfigLanguages(
                    mapOf(key to "urdu")
                )
            )
        }
        // Guards: bare visible/ui ignored,
        // roman-urdu one language.
        assertEquals(
            listOf("ur", "en", "ar"),
            parseConfigLanguages(mapOf("ui" to true))
        )
        assertEquals(
            listOf("ur", "en", "ar"),
            parseConfigLanguages(
                mapOf("visible" to true)
            )
        )
        assertEquals(
            listOf("ur"),
            parseConfigLanguages(
                mapOf("languages" to "roman-urdu")
            )
        )
    }

    // F10: update size/release-notes/forced
    // aliases, kebab twins, space/dash/RLO
    // fingerprint, versionName shadow.
    @Test
    fun updateAliasesAndFingerprint() {
        val hex = "ab".repeat(32)
        val space = List(32) { "ab" }
            .joinToString(" ")
        val dash = List(32) { "ab" }
            .joinToString("-")
        val snake = "{" +
            "\"version-code\":200," +
            "\"version-name\":\"2.0\"," +
            "\"apk-url\":\"https://example.com/a.apk\"," +
            "\"sha-256\":\"$space\"," +
            "\"size_bytes\":123456," +
            "\"release_notes\":\"Notes here\"," +
            "\"is_forced\":true}"
        val parsed = DriveVersionJsonUpdateSource
            .parseVersionJson(snake)
        assertEquals(200, parsed?.versionCode)
        assertEquals("2.0", parsed?.versionName)
        assertEquals(hex, parsed?.sha256)
        assertEquals(123_456L, parsed?.sizeBytes)
        assertEquals("Notes here", parsed?.changelog)
        assertEquals(true, parsed?.isForced)
        // Dash fingerprint, apk_size_bytes,
        // forced_update, releaseNotes.
        val snake2 = "{" +
            "\"versionCode\":201," +
            "\"versionName\":\"2.1\"," +
            "\"apkUrl\":\"https://example.com/b.apk\"," +
            "\"sha256\":\"$dash\"," +
            "\"apk_size_bytes\":654321," +
            "\"releaseNotes\":\"More notes\"," +
            "\"forced_update\":true}"
        val parsed2 = DriveVersionJsonUpdateSource
            .parseVersionJson(snake2)
        assertEquals(hex, parsed2?.sha256)
        assertEquals(654_321L, parsed2?.sizeBytes)
        assertEquals("More notes", parsed2?.changelog)
        assertEquals(true, parsed2?.isForced)
        // RLO riding the fingerprint strips;
        // a control-only versionName does not
        // shadow the good twin.
        val rlo = "{" +
            "\"versionCode\":202," +
            "\"versionName\":\"\\u202E\"," +
            "\"version_name\":\"2.2\"," +
            "\"apkUrl\":\"https://example.com/c.apk\"," +
            "\"sha256\":\"\\u202E$hex\"}"
        val parsed3 = DriveVersionJsonUpdateSource
            .parseVersionJson(rlo)
        assertEquals("2.2", parsed3?.versionName)
        assertEquals(hex, parsed3?.sha256)
        // Guards: malformed space/dash shapes
        // drop the fingerprint; optional stays
        // optional.
        val bad = "{" +
            "\"versionCode\":203," +
            "\"versionName\":\"2.3\"," +
            "\"apkUrl\":\"https://example.com/d.apk\"," +
            "\"sha256\":\"ab cd-ef\"}"
        val parsed4 = DriveVersionJsonUpdateSource
            .parseVersionJson(bad)
        assertNull(parsed4?.sha256)
        assertEquals(false, parsed4?.isForced)
        assertNull(parsed4?.sizeBytes)
    }
}
