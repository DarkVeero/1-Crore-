package com.example

import com.example.data.local.DailyCountEntity
import com.example.data.local.UserProfileEntity
import com.example.floating.FloatingCounterManager
import com.example.notifications.ReminderScheduler
import com.example.qa.boundedConfigSpanOrNull
import com.example.qa.boundedConfigString
import com.example.qa.boundedConfigUrl
import com.example.qa.boundedWebsiteButtonText
import com.example.ui.MainUiState
import com.example.ui.screens.formatDateLabel
import com.example.ui.screens.groupHistoryDays
import com.example.ui.screens.logDateError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

// Round 42 Area A regression tests (written, not run here).
class AreaARound42Test {

    private val mega = "x".repeat(100_000)
    private val megaSpace = " ".repeat(100_000)

    // F1: edit seed + dialog-open baseline are the
    // same clamped pair, so an unchanged Save is a
    // zero delta and Save is never silently disabled
    // by a corrupt negative / Long.MAX row.
    @Test
    fun customEditSeedAndBaselineClampedSame() {
        assertEquals(0L, boundedDisplayCount(-50L))
        assertEquals(
            100_000_000L, boundedDisplayCount(Long.MAX_VALUE)
        )
        assertEquals(1L, boundedDisplayCustomTarget(-9L))
        assertEquals(
            100_000_000L,
            boundedDisplayCustomTarget(Long.MAX_VALUE)
        )
        // Unchanged Save: typed seed - baseline == 0
        // for every corrupt raw value.
        for (raw in listOf(
            -50L, 0L, 42L, Long.MAX_VALUE, Long.MIN_VALUE
        )) {
            val seed = boundedDisplayCount(raw)
            val baseline = boundedDisplayCount(raw)
            assertEquals(0L, seed - baseline)
            assertTrue(seed in 0L..100_000_000L)
        }
    }

    // F2: raw 99:99 coerces to the same 23:59 as a
    // real second slot — one slot, not two tray
    // items / double quota.
    @Test
    fun reminderTimesCoercedBeforeDuplicateGuard() {
        assertEquals(
            23 to 59,
            ReminderScheduler.coercedReminderTime(99, 99)
        )
        assertEquals(
            ReminderScheduler.coercedReminderTime(23, 59),
            ReminderScheduler.coercedReminderTime(99, 99)
        )
        assertEquals(
            0 to 0,
            ReminderScheduler.coercedReminderTime(-5, -1)
        )
        assertEquals(
            18 to 30,
            ReminderScheduler.coercedReminderTime(18, 30)
        )
    }

    // F3: length-10 judge before parse; label /
    // grouping fallbacks unchanged for mega keys.
    @Test
    fun dateKeyLengthJudgedBeforeParse() {
        assertEquals(
            LocalDate.of(2026, 12, 16),
            parseDateKeyOrNull("2026-12-16")
        )
        assertNull(parseDateKeyOrNull(mega))
        assertNull(parseDateKeyOrNull("2026-12-160"))
        assertNull(parseDateKeyOrNull("2026-2-16"))
        assertNull(parseDateKeyOrNull("+2026-12-16"))
        assertNull(parseDateKeyOrNull("2026-13-40"))
        assertNull(parseDateKeyOrNull(null))
        val today = LocalDate.of(2026, 12, 16)
        assertEquals(
            "Today · 16 Dec 2026",
            formatDateLabel("2026-12-16", today)
        )
        // Mega label stays capped, never whole.
        assertTrue(formatDateLabel(mega, today).length <= 40)
        // Grouping: mega key trails ungrouped, the
        // real day still groups.
        val real = DailyCountEntity("u1", "2026-12-16", 5L)
        val corrupt = DailyCountEntity("u1", mega, 5L)
        val (months, ungrouped) =
            groupHistoryDays(listOf(real, corrupt))
        assertEquals(1, months.size)
        assertEquals(listOf(corrupt), ungrouped)
        // Typed log date keeps its named error.
        assertEquals(
            "Enter a valid date as YYYY-MM-DD.",
            logDateError(mega, today)
        )
        assertNull(logDateError("2026-12-16", today))
    }

    // F4: streak / active / best judge the clamped
    // count; a raw Long.MAX future day no longer
    // outranks a real capped day for Best Day.
    @Test
    fun streakActiveBestJudgeClampedCount() {
        val today = LocalDate.of(2026, 12, 16)
        val state = MainUiState(
            profile = UserProfileEntity(
                userId = "u1",
                displayName = "Rza",
                dailyTarget = 100
            ),
            currentDate = today,
            allDays = listOf(
                // Real capped best day first.
                DailyCountEntity(
                    "u1", "2026-12-10", 100_000_000L
                ),
                // Corrupt raw winner before the fix.
                DailyCountEntity(
                    "u1", "2999-01-01", Long.MAX_VALUE
                ),
                DailyCountEntity("u1", "2026-12-16", 150L),
                DailyCountEntity("u1", "2026-12-15", 150L),
                DailyCountEntity("u1", "2026-12-14", -50L)
            )
        )
        // Best is judged clamped: both cap at 100M,
        // the real day (first at the cap) stands.
        assertEquals("2026-12-10", state.bestDay?.dateKey)
        // Round 58 Area A F4: the 2999 day is not
        // a valid day at all (this assert masked
        // it as active before) — negative and
        // future days are not active; the three
        // real days are.
        assertEquals(3, state.activeDaysCount)
        // Streak: today + yesterday meet target,
        // the negative day breaks it.
        assertEquals(2, state.currentStreak)
    }

    // F5: persisted floating group id length-judged
    // before blank/lookup; over-cap reads absent.
    @Test
    fun floatingGroupIdLengthJudged() {
        assertEquals(
            "group-1",
            FloatingCounterManager
                .boundedFloatingGroupIdOrNull("group-1")
        )
        assertEquals(
            "a".repeat(128),
            FloatingCounterManager
                .boundedFloatingGroupIdOrNull("a".repeat(128))
        )
        assertNull(
            FloatingCounterManager
                .boundedFloatingGroupIdOrNull("a".repeat(129))
        )
        assertNull(
            FloatingCounterManager
                .boundedFloatingGroupIdOrNull(mega)
        )
        assertNull(
            FloatingCounterManager
                .boundedFloatingGroupIdOrNull(megaSpace)
        )
        assertNull(
            FloatingCounterManager
                .boundedFloatingGroupIdOrNull(null)
        )
        assertNull(
            FloatingCounterManager
                .boundedFloatingGroupIdOrNull("   ")
        )
    }

    // F6: QaConfig cloud strings span-judged —
    // padded-valid kept, mega span takes the
    // default, no whole-value trim first.
    @Test
    fun qaConfigSpanJudgedPaddedValidMegaDefault() {
        // Footer text (40).
        assertEquals(
            "Visit akqurbat.com",
            boundedWebsiteButtonText(
                megaSpace + "Visit akqurbat.com" + megaSpace
            )
        )
        assertEquals(
            "Coming Soon", boundedWebsiteButtonText(mega)
        )
        assertEquals(
            "Coming Soon",
            boundedWebsiteButtonText("x".repeat(41))
        )
        assertEquals(
            "Coming Soon", boundedWebsiteButtonText(megaSpace)
        )
        // Footer URL (2,048).
        assertEquals(
            "https://example.com",
            boundedConfigUrl(
                megaSpace + "https://example.com" + megaSpace,
                ""
            )
        )
        assertEquals(
            "",
            boundedConfigUrl(
                "https://e.com/" + "x".repeat(3_000), ""
            )
        )
        assertEquals("", boundedConfigUrl(mega, ""))
        // Ask strings share the helper.
        assertEquals(
            "hello",
            boundedConfigString(
                megaSpace + "hello" + megaSpace, "d", 100
            )
        )
        assertEquals(
            "d", boundedConfigString(mega, "d", 100)
        )
        assertEquals(
            "d",
            boundedConfigString("x".repeat(101), "d", 100)
        )
        assertEquals(
            "ur", boundedConfigSpanOrNull("  ur  ", 16)
        )
        assertNull(boundedConfigSpanOrNull(mega, 16))
        assertNull(boundedConfigSpanOrNull(megaSpace, 16))
        assertNull(boundedConfigSpanOrNull(null, 16))
    }
}
