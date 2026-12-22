package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.groups.GroupItem
import com.example.groups.GroupLogic
import com.example.groups.GroupMemberProgress
import com.example.groups.GroupRepository
import com.example.groups.GroupType
import com.example.groups.PendingInviteSaveResult
import com.example.groups.PendingInviteStore
import com.example.groups.isoWeekRangeForKey
import com.example.notifications.formatTopThreeMessage
import com.example.notifications.rankClosedWeekTopThree
import com.example.qa.truncateSurrogateSafe
import com.example.ui.screens.HistoryListItem
import com.example.ui.screens.HistoryWeekKey
import com.example.ui.screens.applyGroupHistoryWeekFloorShares
import java.time.LocalDate
import java.time.YearMonth
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Round 17 Area B regression tests. Transaction / UI /
 * landing-page paths (invite-publish owner arm,
 * duplicate-join launchSingleTop, join.html double-tap
 * serialize + non-Android hide, commit durability) are
 * trace-reviewed; the pure classifiers, parses,
 * sanitizers and pending-wake rules are pinned here.
 * Written, not run (per task instruction).
 */
@RunWith(RobolectricTestRunner::class)
class GroupRound17AreaBTest {

    private lateinit var context: Context
    private val today: LocalDate = LocalDate.of(2026, 12, 15)
    private val todayKey: String = today.toString()
    private val weekKey: String = GroupLogic.currentIsoWeekKey(today)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        TestAuthSeed.clear()
        GroupRepository.resetForTest(context)
        context.getSharedPreferences("pending_invite", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @After
    fun tearDown() {
        TestAuthSeed.clear()
        GroupRepository.resetForTest(context)
        context.getSharedPreferences("pending_invite", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun prefs() = context.getSharedPreferences(
        "one_crore_groups_store_prefs", Context.MODE_PRIVATE
    )

    private fun member(userId: String = "a") = GroupMemberProgress(
        userId = userId,
        displayName = userId,
        todayCount = 0L,
        todayDateKey = todayKey,
        lifetimeTotalCount = 0L,
        weeklyCount = 0L,
        weeklyDateKey = weekKey,
        updatedAtMillis = 100L,
        joinedAtMillis = 0L
    )

    private fun group(
        id: String = "grp_r17b",
        members: List<GroupMemberProgress> = listOf(member()),
        creator: String = "a",
        owners: List<String> = listOf("a"),
        updatedAtMillis: Long = 100L
    ) = GroupItem(
        id = id,
        name = "Halqa",
        inviteCode = "ABC234",
        type = GroupType.MAIN_DUROOD,
        creatorUserId = creator,
        ownerUserIds = owners,
        members = members,
        serverTotalCount = 0L,
        createdAtMillis = 1_700_000_000_000L,
        updatedAtMillis = updatedAtMillis
    )

    // P2-1: a restored sole-creator/member group owes
    // pending-create + invite publish (the offline-create
    // group a backup restore used to lose); the create
    // retry's transaction proves cloud absence /
    // AlreadyInCloud, so no blind overwrite.
    @Test
    fun backupRestore_soleCreatorOwesCreateAndInvite() {
        TestAuthSeed.signIn()
        val restored = GroupRepository.restoreGroupsFromBackup(
            context, "a", listOf(group())
        )
        assertEquals(1, restored)
        assertEquals(
            setOf("grp_r17b|a"),
            prefs().getStringSet("pending_create_sync_ids", emptySet())
        )
        assertEquals(
            setOf("grp_r17b|a"),
            prefs().getStringSet("pending_invite_publish_ids", emptySet())
        )
        assertTrue(GroupRepository.hasPendingGroupOps(context, "a"))
        assertEquals(
            GroupRepository.RestorePendingObligation
                .SoleCreatorCreateAndInvite,
            GroupRepository.restorePendingObligation(group(), "a")
        )
    }

    // P2-1: a multi-member creator restore owes NO
    // pending-create (no creator-only zombie upload /
    // owed-join resurrection); only the invite publish,
    // backed off so a refresh proves cloud state first.
    // A non-creator member owes nothing.
    @Test
    fun backupRestore_multiMemberCreatorInviteBackoffOnly() {
        TestAuthSeed.signIn()
        val multi = group(
            members = listOf(member("a"), member("b")),
            owners = listOf("a", "b")
        )
        val restored = GroupRepository.restoreGroupsFromBackup(
            context, "a", listOf(multi)
        )
        assertEquals(1, restored)
        assertTrue(
            prefs().getStringSet("pending_create_sync_ids", emptySet())
                .orEmpty().isEmpty()
        )
        assertEquals(
            setOf("grp_r17b|a"),
            prefs().getStringSet("pending_invite_publish_ids", emptySet())
        )
        val backoff = prefs().getLong(
            "pending_op_next_attempt_invite|grp_r17b|a", 0L
        )
        assertTrue(backoff > System.currentTimeMillis())
        assertEquals(
            GroupRepository.RestorePendingObligation
                .MultiMemberCreatorInviteBackoff,
            GroupRepository.restorePendingObligation(multi, "a")
        )
        assertEquals(
            GroupRepository.RestorePendingObligation.None,
            GroupRepository.restorePendingObligation(multi, "b")
        )
    }

    // P3-3: surrogate-safe truncation never leaves a lone
    // high surrogate at the cut (group/zikr/member names).
    @Test
    fun truncateName_surrogateSafe() {
        val emoji = "😀" // one surrogate pair
        val name = "a".repeat(59) + emoji + "tail"
        val cut = name.truncateSurrogateSafe(60)
        assertEquals("a".repeat(59), cut)
        assertFalse(cut.last().isHighSurrogate())
        // Pair fully inside the limit survives whole.
        assertEquals(
            "a".repeat(58) + emoji,
            ("a".repeat(58) + emoji + "tail").truncateSurrogateSafe(60)
        )
        assertEquals("short", "short".truncateSurrogateSafe(60))
    }

    // P3-4: creating today's missing headers must not
    // skip the neighbouring partition's missing week
    // chunk (the ISO week spans two months).
    @Test
    fun weekFloor_todayHeadersDoNotSkipOtherPartition() {
        val nov = HistoryWeekKey(YearMonth.of(2026, 11), 5)
        val dec = HistoryWeekKey(YearMonth.of(2026, 12), 1)
        // November present + expanded, its week chunk
        // absent; December (today) absent entirely.
        val built = listOf(
            HistoryListItem.MonthHeader(
                YearMonth.of(2026, 11), 30L, 1, true
            )
        )
        val applied = applyGroupHistoryWeekFloorShares(
            built = built,
            shares = mapOf(nov to 30L, dec to 70L),
            currentYearMonth = YearMonth.of(2026, 12),
            currentWeek = 1,
            monthExpanded = true,
            weekExpanded = true
        )
        val weekHeaders = applied
            .filterIsInstance<HistoryListItem.WeekHeader>()
        assertEquals(2, weekHeaders.size)
        assertEquals(
            70L,
            weekHeaders.first { it.yearMonth == YearMonth.of(2026, 12) }
                .total
        )
        assertEquals(
            30L,
            weekHeaders.first { it.yearMonth == YearMonth.of(2026, 11) }
                .total
        )
        val monthHeaders = applied
            .filterIsInstance<HistoryListItem.MonthHeader>()
        assertEquals(
            60L,
            monthHeaders.first { it.yearMonth == YearMonth.of(2026, 11) }
                .total
        )
    }

    // P3-5: Top 3 names cannot inject fake ranked lines.
    @Test
    fun top3_nameInjectionSanitized() {
        val ranked = rankClosedWeekTopThree(
            listOf(
                "Evil\n2. Fake (9999)" to 100L,
                "Bilal\r\n3. Fake (8888)‮" to 50L
            )
        )
        assertTrue(ranked.none { (name, _) -> name.contains('\n') })
        assertTrue(ranked.none { (name, _) -> name.contains('\r') })
        val message = formatTopThreeMessage(ranked)
        assertFalse(message.contains('\n'))
        assertTrue(message.contains("1. Evil 2. Fake (9999) (100)"))
        assertTrue(message.contains("2. Bilal 3. Fake (8888) (50)"))
        // Blank/control-only names fall back, never blank.
        assertEquals(
            "Member",
            rankClosedWeekTopThree(listOf("\n‮" to 10L)).single().first
        )
    }

    // P3-6 (wake side): an invite-publish entry keyed to
    // a superseded creator wakes ANY effective owner, not
    // only the earliest — owners can publish/heal now.
    @Test
    fun invitePublish_anyOwnerWakes() {
        val local = group(
            members = listOf(member("a"), member("b"), member("c")),
            creator = "departed",
            owners = listOf("b", "c")
        )
        GroupRepository.upsertGroupLocally(context, local)
        prefs().edit()
            .putStringSet(
                "pending_invite_publish_ids",
                setOf("grp_r17b|departed")
            )
            .commit()
        assertTrue(GroupRepository.hasPendingGroupOps(context, "b"))
        assertTrue(GroupRepository.hasPendingGroupOps(context, "c"))
        assertFalse(GroupRepository.hasPendingGroupOps(context, "d"))
    }

    // P3-7: a legacy bare pending join wakes only the
    // account that can land it (member row holder), or
    // anyone when the group is gone (refresh clears the
    // dead entry) — never every account forever.
    @Test
    fun legacyBarePendingJoin_wakeScoped() {
        val local = group(
            members = listOf(member("a"), member("b")),
            creator = "a",
            owners = listOf("a")
        )
        GroupRepository.upsertGroupLocally(context, local)
        prefs().edit()
            .putStringSet("pending_join_sync_ids", setOf("grp_r17b"))
            .commit()
        assertTrue(GroupRepository.hasPendingGroupOps(context, "a"))
        assertTrue(GroupRepository.hasPendingGroupOps(context, "b"))
        assertFalse(GroupRepository.hasPendingGroupOps(context, "c"))

        // Group gone: the dead bare entry wakes a refresh
        // that clears it.
        prefs().edit()
            .putStringSet("pending_join_sync_ids", setOf("grp_gone17"))
            .commit()
        assertTrue(GroupRepository.hasPendingGroupOps(context, "c"))

        // Keyed entries stay strictly their owner's.
        prefs().edit()
            .putStringSet("pending_join_sync_ids", setOf("grp_r17b|b"))
            .commit()
        assertFalse(GroupRepository.hasPendingGroupOps(context, "a"))
        assertTrue(GroupRepository.hasPendingGroupOps(context, "b"))
    }

    // P3-8: a nonexistent W53 (52-week ISO year) refuses
    // instead of rolling into next year's W01; a real
    // W53 resolves; non-canonical forms refuse.
    @Test
    fun isoWeekRange_w53RoundTrip() {
        assertNull(isoWeekRangeForKey("2025-W53"))
        assertNull(isoWeekRangeForKey("2027-W53"))
        val real = isoWeekRangeForKey("2026-W53")
        assertEquals(LocalDate.of(2026, 12, 28), real?.first)
        assertEquals(LocalDate.of(2027, 1, 3), real?.second)
        assertEquals(
            LocalDate.of(2026, 12, 14),
            isoWeekRangeForKey("2026-W51")?.first
        )
        assertNull(isoWeekRangeForKey("2026-W5"))
        assertNull(isoWeekRangeForKey("+2026-W51"))
        assertNull(isoWeekRangeForKey("2026-W54"))
        assertNull(isoWeekRangeForKey("2026-W00"))
    }

    // P3-9: Arabic-Indic / Urdu / fullwidth digits
    // normalize to ASCII and parse.
    @Test
    fun digitInput_arabicUrduFullwidthNormalize() {
        assertEquals("123456", GroupLogic.normalizeDigitInput("١٢٣٤٥٦"))
        assertEquals("123456", GroupLogic.normalizeDigitInput("۱۲۳۴۵۶"))
        assertEquals("123456", GroupLogic.normalizeDigitInput("１２３４５６"))
        assertEquals("100000", GroupLogic.normalizeDigitInput("1٠٠٠٠٠"))
        assertEquals(100_000L, GroupLogic.parseDigitInput("١٠٠٠٠٠"))
        assertEquals(50_000L, GroupLogic.parseDigitInput("۵۰۰۰۰"))
        assertNull(GroupLogic.parseDigitInput("١٢a"))
        assertNull(GroupLogic.parseDigitInput(""))
    }

    // P3-11: ß (and friends) never manufacture code
    // characters — ASCII strip runs before uppercasing,
    // and the pending-invite store validates raw shape.
    @Test
    fun normalizeInviteCode_noManufacturedChars() {
        assertEquals("ABC2", GroupLogic.normalizeInviteCode("ABC2ß"))
        assertEquals("ABC234", GroupLogic.normalizeInviteCode("abc234"))
        assertEquals("ABC234", GroupLogic.normalizeInviteCode(" abc-234 "))
        assertEquals("", GroupLogic.normalizeInviteCode("ßßß"))
        assertEquals("", GroupLogic.normalizeInviteCode("ﬀﬀ"))
        assertEquals(
            PendingInviteSaveResult.INVALID,
            PendingInviteStore.save(context, "ABC2ß", userId = "a")
        )
        assertEquals(
            PendingInviteSaveResult.SAVED,
            PendingInviteStore.save(context, "abc234", userId = "a")
        )
        assertEquals(
            "ABC234",
            PendingInviteStore.peek(context, userId = "a")
        )
    }
}
