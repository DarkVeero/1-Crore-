package com.example

import com.example.data.DuroodRepository
import com.example.data.local.DailyCountEntity
import com.example.data.local.UserProfileEntity
import com.example.notifications.ReminderScheduler
import com.example.ui.MainUiState
import com.example.ui.components.formatPendingSyncSummary
import com.example.ui.screens.buildHistoryListItems
import com.example.ui.screens.groupHistoryDays
import com.example.ui.screens.last14DaysChartDescription
import com.example.widget.WidgetAndFloatingBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

// Round 41 Area A regression tests (written, not run here).
class AreaARound41Test {

    private val mega = "x".repeat(100_000)
    private val megaSpace = " ".repeat(100_000)

    // F1: cloud salvage span-judges before trim/parse;
    // padded-valid values still salvage.
    @Test
    fun salvageSpanJudgedBeforeParse() {
        assertEquals(123L, DuroodRepository.salvageCloudLong("123"))
        assertEquals(
            123L,
            DuroodRepository.salvageCloudLong(
                megaSpace + "123" + megaSpace
            )
        )
        assertNull(
            DuroodRepository.salvageCloudLong("9".repeat(100_000))
        )
        assertNull(DuroodRepository.salvageCloudLong(mega))
        assertNull(DuroodRepository.salvageCloudLong(megaSpace))
        // Boolean span <= 8.
        val padded = DuroodRepository.salvageCloudProfile(
            mapOf("remindersEnabled" to megaSpace + "false" + megaSpace)
        )
        assertEquals(false, padded.remindersEnabled)
        val megaBool = DuroodRepository.salvageCloudProfile(
            mapOf("remindersEnabled" to "true" + mega)
        )
        assertNull(megaBool.remindersEnabled)
        // Mega theme judged by length first, reads absent.
        val megaTheme = DuroodRepository.salvageCloudProfile(
            mapOf("themeMode" to mega)
        )
        assertNull(megaTheme.themeMode)
    }

    // F1: name cleaning copies only the bounded head;
    // padded-valid and over-cap names clean as before,
    // blank reads absent (never the fallback) in salvage.
    @Test
    fun boundedNameCleaning() {
        // Bounded strip window (Round 56): padding
        // inside the window cleans to the name; a
        // mega pad past it reads absent -> fallback.
        assertEquals(
            "Rza",
            DuroodRepository.cleanProfileName(
                " ".repeat(2_000) + "Rza" + megaSpace
            )
        )
        assertEquals(
            "Friend",
            DuroodRepository.cleanProfileName(megaSpace + "Rza" + megaSpace)
        )
        assertEquals(
            80,
            DuroodRepository.cleanProfileName(mega).length
        )
        assertEquals(
            "Friend",
            DuroodRepository.cleanProfileName(megaSpace)
        )
        assertNull(DuroodRepository.boundedCleanNameOrNull(megaSpace))
        assertEquals(
            "Counter",
            DuroodRepository.sanitizeCloudName(megaSpace, "Counter")
        )
        val blankCloud = DuroodRepository.salvageCloudProfile(
            mapOf("displayName" to megaSpace)
        )
        assertNull(blankCloud.displayName)
        val megaCloud = DuroodRepository.salvageCloudProfile(
            mapOf("displayName" to mega)
        )
        assertEquals(80, megaCloud.displayName!!.length)
    }

    // F1: delta stamps length-judged before blank scan;
    // earliest dateKey length-10 before parse.
    @Test
    fun deltaStampsAndEarliestDateKeyBounded() {
        val parsed = DuroodRepository.parseDeltaStamps(
            mapOf(
                "device1" to "t123-abc",
                mega to "t123-abc",
                "device2" to mega,
                "   " to "t123-abc"
            )
        )
        assertEquals(mapOf("device1" to "t123-abc"), parsed)
        val zone = ZoneId.of("Asia/Karachi")
        assertEquals(
            LocalDate.of(2026, 12, 1).atStartOfDay(zone)
                .toInstant().toEpochMilli(),
            DuroodRepository.parseEarliestDateKeyMillis(
                "2026-12-01", zone
            )
        )
        assertNull(
            DuroodRepository.parseEarliestDateKeyMillis(mega, zone)
        )
        assertNull(
            DuroodRepository.parseEarliestDateKeyMillis(
                "2026-12-1", zone
            )
        )
        assertNull(
            DuroodRepository.parseEarliestDateKeyMillis(null, zone)
        )
    }

    // F2: setup seed candidates bounded through the
    // display cap; blank-within-cap falls through.
    @Test
    fun setupSeedBounded() {
        assertEquals(
            80,
            capErrorDetailTextOrNull(mega, MAX_DISPLAY_NAME_CHARS)!!
                .length
        )
        assertNull(
            capErrorDetailTextOrNull(
                megaSpace, MAX_DISPLAY_NAME_CHARS
            )
        )
        assertEquals(
            "Friend",
            boundedNameForDisplay(megaSpace, "Friend")
        )
        assertEquals(
            "Rza",
            boundedNameForDisplay("Rza", "Friend")
        )
    }

    // F3: stored/override uid raw-length judged before
    // trim; mega/blank absent, padded real uid kept.
    @Test
    fun boundedUidJudge() {
        assertEquals(
            "uid123",
            WidgetAndFloatingBridge.boundedUidOrNull(" uid123 ")
        )
        assertEquals(
            "a".repeat(128),
            WidgetAndFloatingBridge.boundedUidOrNull("a".repeat(128))
        )
        assertNull(
            WidgetAndFloatingBridge.boundedUidOrNull("a".repeat(129))
        )
        assertNull(WidgetAndFloatingBridge.boundedUidOrNull(mega))
        assertNull(WidgetAndFloatingBridge.boundedUidOrNull(megaSpace))
        assertNull(WidgetAndFloatingBridge.boundedUidOrNull(null))
        assertNull(WidgetAndFloatingBridge.boundedUidOrNull("   "))
    }

    // F3: mega override/stored never becomes the
    // counting identity; real identity still wins.
    @Test
    fun verifiedUserIdRejectsMega() {
        val noAuth = WidgetAndFloatingBridge.FirebaseIdentity(
            false, null
        )
        assertEquals(
            WidgetAndFloatingBridge.FALLBACK_USER_ID,
            WidgetAndFloatingBridge.verifiedUserId(
                mega, mega, noAuth, false
            )
        )
        assertEquals(
            "uid_a",
            WidgetAndFloatingBridge.verifiedUserId(
                null, " uid_a ", noAuth, false
            )
        )
        val signedIn = WidgetAndFloatingBridge.FirebaseIdentity(
            true, "uid_a"
        )
        // Mega override disagrees with nobody real:
        // it reads absent, signed-in uid counts.
        assertEquals(
            "uid_a",
            WidgetAndFloatingBridge.verifiedUserId(
                mega, null, signedIn, false
            )
        )
        assertFalse(
            WidgetAndFloatingBridge.widgetTapIdentityStillValid(
                mega, noAuth, false, mega
            )
        )
        assertTrue(
            WidgetAndFloatingBridge.widgetTapIdentityStillValid(
                "uid_a", noAuth, false, " uid_a "
            )
        )
        // Reminder identity: mega config uid never arms.
        assertFalse(
            ReminderScheduler.reminderUidAllowed(
                signedOut = false,
                authAvailable = false,
                firebaseUid = null,
                targetUid = mega
            )
        )
        assertTrue(
            ReminderScheduler.reminderUidAllowed(
                signedOut = false,
                authAvailable = true,
                firebaseUid = "uid_a",
                targetUid = " uid_a "
            )
        )
    }

    // F4: display clamps.
    @Test
    fun displayClamps() {
        assertEquals(0L, boundedDisplayCount(-5L))
        assertEquals(
            100_000_000L, boundedDisplayCount(Long.MAX_VALUE)
        )
        assertEquals(42L, boundedDisplayCount(42L))
        assertEquals(0L, boundedDisplayTotal(-1L))
        // Round 44 Area A F6: total clamps to the
        // sane rows x per-day-cap bound, not raw.
        assertEquals(
            MAX_DISPLAY_TOTAL,
            boundedDisplayTotal(Long.MAX_VALUE)
        )
        assertEquals(42L, boundedDisplayTotal(42L))
        assertEquals(1, boundedDisplayDailyTarget(0))
        assertEquals(1, boundedDisplayDailyTarget(-9))
        assertEquals(
            10_000_000, boundedDisplayDailyTarget(Int.MAX_VALUE)
        )
        assertEquals(2600, boundedDisplayDailyTarget(2600))
        assertEquals(1L, boundedDisplayCustomTarget(0L))
        assertEquals(
            100_000_000L,
            boundedDisplayCustomTarget(Long.MAX_VALUE)
        )
    }

    // F4: MainUiState target/average clamped; pending
    // summary never negative; reminder judgement clamped.
    @Test
    fun corruptCountsRenderClamped() {
        val state = MainUiState(
            profile = UserProfileEntity(
                userId = "u1",
                displayName = "Rza",
                dailyTarget = Int.MAX_VALUE
            ),
            allDays = listOf(
                DailyCountEntity("u1", "2026-12-01", Long.MAX_VALUE),
                DailyCountEntity("u1", "2026-12-02", -50L)
            )
        )
        assertEquals(10_000_000, state.dailyTarget)
        assertEquals(100_000_000L, state.averagePerActiveDay)
        assertEquals(
            "Pending upload",
            formatPendingSyncSummary(-10L, -2)
        )
        assertTrue(
            formatPendingSyncSummary(5L, 1).contains("5 Durood")
        )
        // Tray: Int.MAX target judged at ONE_CRORE.
        assertFalse(
            ReminderScheduler.isTargetIncomplete(
                10_000_000L, Int.MAX_VALUE.toLong()
            )
        )
        assertTrue(
            ReminderScheduler.isTargetIncomplete(
                -5L, Int.MAX_VALUE.toLong()
            )
        )
        assertFalse(
            ReminderScheduler.isTargetIncomplete(
                Long.MAX_VALUE, 2600L
            )
        )
    }

    // F4: history header sums use clamped days; chart
    // description clamps count and target.
    @Test
    fun historyAndChartClamped() {
        val days = listOf(
            DailyCountEntity("u1", "2026-12-01", Long.MAX_VALUE),
            DailyCountEntity("u1", "2026-12-02", -50L)
        )
        val (months, ungrouped) = groupHistoryDays(days)
        val items = buildHistoryListItems(
            monthsMap = months,
            ungroupedDays = ungrouped,
            expandedYears = emptySet(),
            expandedMonths = setOf(
                java.time.YearMonth.of(2026, 12)
            ),
            expandedWeeks = emptySet(),
            currentYear = 2026
        )
        val monthTotal = items.filterIsInstance<
            com.example.ui.screens.HistoryListItem.MonthHeader
        >().single().total
        assertEquals(100_000_000L, monthTotal)
        val desc = last14DaysChartDescription(
            listOf(LocalDate.of(2026, 12, 1) to -5L),
            Int.MAX_VALUE.toLong()
        )
        assertTrue(desc.contains("10,000,000"))
        assertFalse(desc.contains("-5"))
    }
}
