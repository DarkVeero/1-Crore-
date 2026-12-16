package com.example

import com.example.announcements.stripUrlFormatControls
import com.example.data.DuroodRepository
import com.example.data.GlobalStatsCache
import com.example.data.local.DailyCountEntity
import com.example.data.local.healedBoundedMillis
import com.example.data.local.nameNeedsHeal
import com.example.qa.parseConfigLanguages
import com.example.ui.MainUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

// Round 58 Area A regression tests (written, not
// run here — Gradle is blocked in this cell).
class AreaARound58Test {

    // F1: Nd-digit milestone commas normalise
    // instead of crashing (isDigit passed them,
    // ASCII-only toLong threw — uncaught on the
    // snapshot-listener path).
    @Test
    fun milestoneNdDigitsNormaliseNoCrash() {
        // Arabic-Indic scalar + mixed list entry.
        assertEquals(
            listOf(50_000L),
            GlobalStatsCache.parseMilestoneScalar(
                "\u0665\u0660,\u0660\u0660\u0660"
            )
        )
        assertEquals(
            listOf(50_000L),
            GlobalStatsCache.parseMilestoneList(
                listOf("50,\u0660\u0660\u0660")
            )
        )
        // Fullwidth, both shapes.
        assertEquals(
            listOf(50_000L),
            GlobalStatsCache.parseMilestoneScalar(
                "\uFF15\uFF10,\uFF10\uFF10\uFF10"
            )
        )
        assertEquals(
            listOf(50_000L),
            GlobalStatsCache.parseMilestoneList(
                listOf("\uFF15\uFF10,\uFF10\uFF10\uFF10")
            )
        )
        // Through the alias judge (listener shape).
        assertEquals(
            listOf(50_000L),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf(
                    "sentMilestones" to
                        "\u0665\u0660,\u0660\u0660\u0660"
                )
            )
        )
        // Cached plain-list judge normalises too.
        assertEquals(
            listOf(50_000L, 100_000L),
            GlobalStatsCache.parseCachedMilestones(
                "\u0665\u0660\u0660\u0660\u0660," +
                    "\u0661\u0660\u0660\u0660\u0660\u0660"
            )
        )
        // Guard: the thousands-list ambiguity
        // reading is unchanged, both shapes.
        assertEquals(
            listOf(50_000L, 100_000L),
            GlobalStatsCache.parseMilestoneScalar(
                "50,000,100,000"
            )
        )
        assertEquals(
            listOf(50_000L, 100_000L),
            GlobalStatsCache.parseMilestoneList(
                listOf("50,000,100,000")
            )
        )
        // Guard: leading '+' stays accepted.
        assertEquals(
            listOf(50_000L),
            GlobalStatsCache.parseMilestoneScalar(
                "+50,000"
            )
        )
        // Junk segment: no crash, separator
        // fallback keeps the real value.
        assertEquals(
            listOf(50L),
            GlobalStatsCache.parseMilestoneList(
                listOf("\u0665\u0660,abc")
            )
        )
    }

    // F2: one comma fallback both shapes; the
    // false judge knows off/disabled/pending/
    // none and Nd zero.
    @Test
    fun milestoneShapeParityAndFalseForms() {
        for (text in listOf("50,00", "50,0000")) {
            assertEquals(
                listOf(50L),
                GlobalStatsCache.parseMilestoneScalar(
                    text
                )
            )
            assertEquals(
                listOf(50L),
                GlobalStatsCache.parseMilestoneList(
                    listOf(text)
                )
            )
        }
        // A trailing zero segment never invents
        // a thousands value, either shape.
        assertEquals(
            listOf(50_000L),
            GlobalStatsCache.parseMilestoneScalar(
                "50000,0"
            )
        )
        assertEquals(
            listOf(50_000L),
            GlobalStatsCache.parseMilestoneList(
                listOf("50000,0")
            )
        )
        for (falseForm in listOf(
            "off", "disabled", "pending", "none",
            "OFF", " Pending ",
            "\u0660", "\u0660\u0660",
            "\u0660.\u0660", "-\u0660",
            "\u0660\u066B\u0660"
        )) {
            assertTrue(
                falseForm,
                GlobalStatsCache
                    .isExplicitFalseMilestoneValue(
                        falseForm
                    )
            )
        }
        // Guards: real sent forms stay sent.
        for (sentForm in listOf(
            "on", "sent", "true", "\u0661", "1"
        )) {
            assertFalse(
                sentForm,
                GlobalStatsCache
                    .isExplicitFalseMilestoneValue(
                        sentForm
                    )
            )
        }
        // Map shape: pending is not sent, the
        // sent neighbour still counts.
        assertEquals(
            listOf(200_000L),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf(
                    "sentMilestones" to mapOf(
                        "100000" to "pending",
                        "200000" to "sent"
                    )
                )
            )
        )
        assertEquals(
            emptyList<Long>(),
            GlobalStatsCache.parseMilestoneAliases(
                mapOf(
                    "sentMilestones" to mapOf(
                        "100000" to "off"
                    )
                )
            )
        )
    }

    // F3: Co invisible in names only (labels
    // keep icon-font Co); Zl/Zp space-convert.
    @Test
    fun namePrivateUseAndLineSeparators() {
        assertNull(boundedCleanedNameOrNull("\uE000"))
        assertEquals(
            "Ali Rza",
            boundedCleanedNameOrNull("Ali\uE000Rza")
        )
        assertEquals(
            "Friend",
            boundedNameForDisplay("\uE000", "Friend")
        )
        assertTrue(nameNeedsHeal("Ali\uE000Rza"))
        // Label guard: Co rides a label verbatim.
        assertEquals(
            "A\uE000B",
            stripUrlFormatControls("A\uE000B")
        )
        // Space-convert preserves the boundary.
        assertEquals(
            "Ali Rza",
            boundedCleanedNameOrNull("Ali\u2028Rza")
        )
        assertEquals(
            "Ali Rza",
            boundedCleanedNameOrNull("Ali\u2029Rza")
        )
        assertEquals(
            "Ali Rza",
            stripInvisibleNameChars("Ali\u2028Rza")
        )
        assertTrue(nameNeedsHeal("Ali\u2028Rza"))
        // Separator-only is not a name.
        assertNull(boundedCleanedNameOrNull("\u2028"))
        assertNull(boundedCleanedNameOrNull("\u2029"))
    }

    // F4: stats judge one valid-days list
    // (2000-01-01..today+2) for active/best/
    // average; corrupt future/ancient/junk days
    // never win, count, or feed the average.
    @Test
    fun statsValidDaysOnly() {
        val today = LocalDate.of(2026, 12, 16)
        val state = MainUiState(
            currentDate = today,
            allDays = listOf(
                // DAO dateKey DESC order: the
                // corrupt future day first.
                DailyCountEntity(
                    "u1", "2999-01-01", Long.MAX_VALUE
                ),
                DailyCountEntity(
                    "u1", "2026-12-10", 100_000_000L
                ),
                DailyCountEntity(
                    "u1", "1999-12-31", 100_000_000L
                ),
                DailyCountEntity(
                    "u1", "junk", 100_000_000L
                ),
                // today+2 counts (+2 window kept
                // consistent everywhere).
                DailyCountEntity(
                    "u1", "2026-12-18", 300L
                ),
                // today+3 does not.
                DailyCountEntity(
                    "u1", "2026-12-19", 100_000_000L
                ),
                DailyCountEntity(
                    "u1", "2026-12-16", 100L
                )
            )
        )
        assertEquals(3, state.activeDaysCount)
        assertEquals("2026-12-10", state.bestDay?.dateKey)
        // (100,000,000 + 300 + 100 + 1) / 3.
        assertEquals(33_333_467L, state.averagePerActiveDay)
        // All-invalid reads empty, never nonsense.
        val corruptOnly = MainUiState(
            currentDate = today,
            allDays = listOf(
                DailyCountEntity(
                    "u1", "2999-01-01", Long.MAX_VALUE
                )
            )
        )
        assertEquals(0, corruptOnly.activeDaysCount)
        assertNull(corruptOnly.bestDay)
        assertEquals(0L, corruptOnly.averagePerActiveDay)
    }

    // F5: languages string separators widened;
    // list / roman-urdu / English (US) guards.
    @Test
    fun configLanguagesSeparators() {
        for (text in listOf(
            "ur\u060Cen", "ur:en", "ur+en",
            "ur\u00A0en", "ur_en",
            "ur\u061Ben", "ur\uFF0Cen"
        )) {
            assertEquals(
                text,
                listOf("ur", "en"),
                parseConfigLanguages(
                    mapOf("languages" to text)
                )
            )
        }
        // Guards unchanged.
        assertEquals(
            listOf("ur", "en"),
            parseConfigLanguages(
                mapOf(
                    "languages" to listOf("ur", "en")
                )
            )
        )
        assertEquals(
            listOf("ur"),
            parseConfigLanguages(
                mapOf("languages" to "roman-urdu")
            )
        )
        assertEquals(
            listOf("ur"),
            parseConfigLanguages(
                mapOf(
                    "languages" to
                        listOf("roman-urdu")
                )
            )
        )
        assertEquals(
            listOf("en"),
            parseConfigLanguages(
                mapOf("languages" to "English (US)")
            )
        )
        assertEquals(
            listOf("en"),
            parseConfigLanguages(
                mapOf(
                    "languages" to
                        listOf("English (US)")
                )
            )
        )
        assertEquals(
            listOf("ur", "en"),
            parseConfigLanguages(
                mapOf("languages" to "ur,en")
            )
        )
    }

    // F6: saturate low end — a bound below the
    // plausible floor reads unknown (0) in both
    // bounded-millis judges.
    @Test
    fun boundedMillisLowEndCap() {
        val valid = 1_767_225_600_000L
        val week = 7L * 24L * 60L * 60L * 1000L
        for (now in listOf(0L, Long.MIN_VALUE)) {
            assertEquals(
                0L,
                DuroodRepository.boundedCloudMillis(
                    valid, now
                )
            )
            assertEquals(
                0L,
                healedBoundedMillis(valid, now)
            )
        }
        // Boundary: cap exactly at the floor
        // still bounds; one ms below reads 0.
        val floor = 946_684_800_000L
        assertEquals(
            floor,
            DuroodRepository.boundedCloudMillis(
                valid, floor - week
            )
        )
        assertEquals(
            0L,
            DuroodRepository.boundedCloudMillis(
                valid, floor - week - 1L
            )
        )
        assertEquals(
            floor,
            healedBoundedMillis(valid, floor - week)
        )
        // Guards: normal now passes / caps +7d.
        assertEquals(
            valid,
            DuroodRepository.boundedCloudMillis(
                valid, valid
            )
        )
        assertEquals(
            valid + week,
            DuroodRepository.boundedCloudMillis(
                Long.MAX_VALUE, valid
            )
        )
        assertEquals(
            valid + week,
            healedBoundedMillis(Long.MAX_VALUE, valid)
        )
    }
}
