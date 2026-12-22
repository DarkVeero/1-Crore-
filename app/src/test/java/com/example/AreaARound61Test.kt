package com.example

import com.example.badges.MilestoneBadgeManager
import com.example.data.BackupCodec
import com.example.data.DuroodRepository
import com.example.data.GlobalStatsCache
import com.example.groups.GroupLogic
import com.example.qa.parseAiEnabled
import com.example.qa.parseConfigLanguages
import com.example.ui.screens.normalizeYearsInput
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

// Round 61 Area A regression tests (written, not
// run here — Gradle is blocked in this cell).
// Triage C: org.json / SettingsScreen clinit need Android shadows.
@RunWith(RobolectricTestRunner::class)
class AreaARound61Test {

    // F1: sync repair bounds cap at the 2100
    // ceiling; legit now unchanged.
    @Test
    fun syncRepairCeiling() {
        val ceiling = 4_102_444_800_000L
        val now = 1_767_225_600_000L
        // A stamp past the ceiling under a
        // Long.MAX wall needs repair.
        assertTrue(
            DuroodRepository.cloudTimestampNeedsRepair(
                Timestamp(4_102_444_801L, 0),
                Long.MAX_VALUE
            )
        )
        assertEquals(
            ceiling,
            DuroodRepository.cloudStampRepairValue(
                Long.MAX_VALUE, Long.MAX_VALUE
            )
        )
        // Guards: legit now / ceiling pass.
        assertFalse(
            DuroodRepository.cloudTimestampNeedsRepair(
                Timestamp(Date(now)), now
            )
        )
        assertFalse(
            DuroodRepository.cloudTimestampNeedsRepair(
                Timestamp(Date(now)), Long.MAX_VALUE
            )
        )
        assertNull(
            DuroodRepository.cloudStampRepairValue(
                now, now
            )
        )
        assertNull(
            DuroodRepository.cloudStampRepairValue(
                ceiling, Long.MAX_VALUE
            )
        )
        // Far-future still heals to now+7d.
        assertEquals(
            now + 7L * 24L * 60L * 60L * 1000L,
            DuroodRepository.cloudStampRepairValue(
                now + 8L * 24L * 60L * 60L * 1000L,
                now
            )
        )
    }

    // F2: bounded server stamp floors at 2000.
    @Test
    fun globalServerFloor2000() {
        val now = 1_767_225_600_000L
        val floor = 946_684_800_000L
        for (raw in listOf(
            Long.MIN_VALUE, -1L, 0L, 1L,
            floor - 1L
        )) {
            assertEquals(
                raw.toString(), 0L,
                GlobalStatsCache
                    .boundedServerUpdatedAtMillis(
                        raw, now
                    )
            )
        }
        // Guards: floor and legit now pass.
        assertEquals(
            floor,
            GlobalStatsCache
                .boundedServerUpdatedAtMillis(
                    floor, now
                )
        )
        assertEquals(
            now,
            GlobalStatsCache
                .boundedServerUpdatedAtMillis(
                    now, now
                )
        )
    }

    // F3: years sign/letter/slash refuse whole;
    // 2024/3002/06D4 decimal folds.
    @Test
    fun yearsRefuseAndDecimalFolds() {
        for (bad in listOf(
            "-1.5", "+2", "\u22121", "1e5",
            "2 years", "1/2", "1\u20442",
            "1\uFF0F2", "abc1"
        )) {
            assertNull(bad, normalizeYearsInputOrNull(bad))
        }
        for (sep in listOf(
            "\u2024", "\u3002", "\u06D4"
        )) {
            assertEquals(
                sep, "1.5",
                normalizeYearsInputOrNull("1${sep}5")
            )
            assertEquals(
                sep, "1.5",
                normalizeYearsInput("1${sep}5")
            )
        }
        // Guards: plain, comma decimal, blank,
        // padded spaces unchanged.
        assertEquals(
            "10.54", normalizeYearsInputOrNull("10.54")
        )
        assertEquals(
            "1.5", normalizeYearsInputOrNull("1,5")
        )
        assertEquals("", normalizeYearsInputOrNull(""))
        assertEquals(
            "2.5", normalizeYearsInputOrNull(" 2 . 5 ")
        )
    }

    // F4: decimal-comma grouping invents no
    // count; lakh grouping stays; field 066C
    // and thin/tab grouping read.
    @Test
    fun groupingLastGroupValidation() {
        val fetchedAt = 1_767_225_600_000L
        fun bounded(raw: String) = BackupCodec.boundedLong(
            JSONObject().put("count", raw),
            "count", 0L..100_000_000L
        )
        fun global(raw: String) =
            GlobalStatsCache.parseGlobalStatsDocument(
                true,
                mapOf(
                    "totalCount" to raw,
                    "userCount" to 1L
                ),
                fetchedAt
            )
        for (bad in listOf(
            "1,5", "12,34", "1,00", "100,00",
            "1,0,000", "1,000,00", "1234,567"
        )) {
            assertNull(bad, bounded(bad))
            assertNull(
                bad,
                DuroodRepository.salvageCloudLong(bad)
            )
            assertNull(bad, global(bad))
            assertNull(
                bad,
                GroupLogic.integerInputOrNull(bad, 12)
            )
        }
        // Lakh guard + western guard.
        for ((grouped, value) in listOf(
            "1,00,000" to 100_000L,
            "10,00,000" to 1_000_000L,
            "1,00,00,000" to 10_000_000L,
            "1,000,000" to 1_000_000L,
            "100,000" to 100_000L
        )) {
            assertEquals(grouped, value, bounded(grouped))
            assertEquals(
                grouped, value,
                DuroodRepository.salvageCloudLong(grouped)
            )
        }
        // Field: Arabic thousands, thin space
        // and tab grouping read plain.
        for (grouped in listOf(
            "1\u066C000", "1\u2009000", "1\t000",
            "1,00,000"
        )) {
            assertEquals(
                grouped,
                grouped.filter { it.isDigit() },
                GroupLogic.integerInputOrNull(
                    grouped, 12
                )
            )
        }
        assertEquals(
            1_000L, bounded("1\u2009000")
        )
        assertEquals(1_000L, bounded("1\t000"))
    }

    // F5: badge Arabic semicolon / comma /
    // pipe / newline entries, grouped millis
    // preserved.
    @Test
    fun badgeSeparatorsGroupedMillis() {
        val now = 1_767_225_600_000L
        val grouped = "1,767,225,600,000"
        for (sep in listOf(
            "\u061B", ",", "|", "\n", "\r\n", ";"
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
        // Grouped millis alone and beside a
        // comma-separated next entry.
        assertEquals(
            mapOf(1 to now),
            MilestoneBadgeManager.parseTimestamps(
                "1:$grouped", nowMillis = now
            )
        )
        assertEquals(
            mapOf(1 to now, 2 to now),
            MilestoneBadgeManager.parseTimestamps(
                "1:$grouped,2:$now",
                nowMillis = now
            )
        )
        assertEquals(
            mapOf(1 to now, 2 to now),
            MilestoneBadgeManager.parseTimestamps(
                "1:1 767 225 600 000\u061B2:$now",
                nowMillis = now
            )
        )
        // Guard: decimal-comma millis rejects.
        assertEquals(
            emptyMap<Int, Long>(),
            MilestoneBadgeManager.parseTimestamps(
                "1:1,5", nowMillis = now
            )
        )
    }

    // F6: milestone status words + double-space
    // phrase collapse; sent forms stay sent.
    @Test
    fun milestoneStatusWords() {
        for (falseForm in listOf(
            "withdrawn", "annulled", "voided",
            "suppressed", "muted", "stopped",
            "halted", "terminated", "trashed",
            "retired", "deprecated", "obsolete",
            "shelved", "parked", "locked",
            "banned", "never  sent", "not  sent",
            "on  hold", "never\tsent"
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
            "true", "sent", "on", "1",
            "1767225600000", "active", "live"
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

    // F7: QaConfig ai twins, language
    // separators and keys; guards unchanged.
    @Test
    fun qaConfigAiAndLanguages() {
        for (key in listOf(
            "useGemini", "use_gemini",
            "use-gemini", "aiActive",
            "ai_active", "ai-active",
            "AIEnabled", "geminiActive"
        )) {
            assertFalse(key, parseAiEnabled(mapOf(key to false)))
            assertTrue(key, parseAiEnabled(mapOf(key to true)))
            assertFalse(key, parseAiEnabled(mapOf(key to "false")))
        }
        // Canonical guard still wins.
        assertTrue(
            parseAiEnabled(
                mapOf(
                    "aiEnabled" to true,
                    "useGemini" to false
                )
            )
        )
        for (sep in listOf(
            "\u2013", "\u2014", "\u2212",
            "\u2010", "\uFF0D", "\u2009",
            "\u2003", "\u205F", "\uFF1A",
            "\uFF5C", "\uFF0F", "\uFF0E",
            "\u30FB", "\uFF65", "\u061F",
            "\u06D4", "\u066A", "\u066D"
        )) {
            assertEquals(
                sep,
                listOf("ur", "en"),
                parseConfigLanguages(
                    mapOf("languages" to "ur${sep}en")
                )
            )
            assertEquals(
                sep,
                listOf("ur", "en"),
                parseConfigLanguages(
                    mapOf(
                        "languages" to
                            listOf("ur${sep}en")
                    )
                )
            )
        }
        for (key in listOf(
            "allowedLanguages",
            "allowed_languages",
            "activeLanguages",
            "active_languages",
            "enabled_langs", "availableLangs",
            "available-langs"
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
        // Guards: roman-urdu one language,
        // bare active boolean ignored.
        assertEquals(
            listOf("ur"),
            parseConfigLanguages(
                mapOf("languages" to "roman-urdu")
            )
        )
        assertEquals(
            listOf("ur", "en", "ar"),
            parseConfigLanguages(
                mapOf("active" to true)
            )
        )
    }

    // F8: embedded invisible class is a space
    // boundary, never a join; ZWNJ/airaab stay.
    @Test
    fun nameEmbeddedInvisibleBoundary() {
        for (invisible in listOf(
            "\u200B", "\uFEFF", "\u00AD",
            "\u2060", "\u202E", "\uE000",
            "\u0378", "\u061C", "\u200E"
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
        // Edge / doubled invisibles leave no
        // padding; invisible-only falls back.
        assertEquals(
            "Ali",
            boundedCleanedNameOrNull("\u200BAli\u202E")
        )
        assertEquals(
            "Ali Rza",
            boundedCleanedNameOrNull(
                "Ali\u200B\u200BRza"
            )
        )
        assertNull(boundedCleanedNameOrNull("\u200B\uFEFF"))
        // Guards: internal ZWNJ and airaab ride
        // verbatim, typed padding unchanged.
        val zwnj = "\u0639\u0644\u06CC\u200C\u0631\u0636\u0627"
        assertEquals(zwnj, boundedCleanedNameOrNull(zwnj))
        val airaab =
            "\u0645\u064F\u062D\u064E\u0645\u064E\u0651\u062F"
        assertEquals(
            airaab, boundedCleanedNameOrNull(airaab)
        )
        assertEquals(
            " Ali ", boundedNameForDisplay(" Ali ", "Friend")
        )
    }

    // F9: update snake_case aliases first-valid,
    // colon-separated fingerprint.
    @Test
    fun updateSnakeAliasesAndColonFingerprint() {
        val hex = "ab".repeat(32)
        val colon = List(32) { "ab" }
            .joinToString(":")
        val snake = "{" +
            "\"version_code\":200," +
            "\"version_name\":\"2.0\"," +
            "\"apk_url\":\"https://example.com/a.apk\"," +
            "\"sha_256\":\"$colon\"}"
        val parsed = DriveVersionJsonUpdateSource
            .parseVersionJson(snake)
        assertEquals(200, parsed?.versionCode)
        assertEquals("2.0", parsed?.versionName)
        assertEquals(
            "https://example.com/a.apk",
            parsed?.downloadUrl
        )
        assertEquals(hex, parsed?.sha256)
        // download_url + apk_sha256 twins.
        val snake2 = "{" +
            "\"version_code\":201," +
            "\"version_name\":\"2.1\"," +
            "\"download_url\":\"https://example.com/b.apk\"," +
            "\"apk_sha256\":\"$hex\"}"
        val parsed2 = DriveVersionJsonUpdateSource
            .parseVersionJson(snake2)
        assertEquals(201, parsed2?.versionCode)
        assertEquals(hex, parsed2?.sha256)
        // First-valid: malformed canonicals do
        // not shadow good snake twins.
        val shadowed = "{" +
            "\"versionCode\":\"junk\"," +
            "\"version_code\":202," +
            "\"versionName\":\"2.2\"," +
            "\"apkUrl\":\"not a url\"," +
            "\"apk_url\":\"https://example.com/c.apk\"," +
            "\"sha256\":\"junk\"," +
            "\"sha_256\":\"$colon\"}"
        val parsed3 = DriveVersionJsonUpdateSource
            .parseVersionJson(shadowed)
        assertEquals(202, parsed3?.versionCode)
        assertEquals(
            "https://example.com/c.apk",
            parsed3?.downloadUrl
        )
        assertEquals(hex, parsed3?.sha256)
        // Guard: a malformed colon shape drops
        // the fingerprint, never invents one.
        val badColon = "{" +
            "\"versionCode\":203," +
            "\"versionName\":\"2.3\"," +
            "\"apkUrl\":\"https://example.com/d.apk\"," +
            "\"sha256\":\"ab:cd\"}"
        assertNull(
            DriveVersionJsonUpdateSource
                .parseVersionJson(badColon)?.sha256
        )
    }
}
